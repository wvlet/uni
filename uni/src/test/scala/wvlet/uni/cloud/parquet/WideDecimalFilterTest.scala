package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.thrift.TStruct
import wvlet.uni.test.UniTest

import java.io.ByteArrayOutputStream

/** Row filters and statistics on DECIMAL columns stored as bytes */
class WideDecimalFilterTest extends UniTest:

  private val fixedLength    = ParquetType.decimal(38, 2)
  private val variableLength = ParquetType.Primitive(
    PhysicalType.BYTE_ARRAY,
    Some(LogicalType.Decimal(2, 38))
  )

  // Rising from about -200 to 200, so row groups have distinct ranges and one spans zero. 1.27 and
  // 1.28 differ in the sign bit of their last byte.
  private val values: IndexedSeq[Option[BigDecimal]] = (0 until 4000).map { i =>
    Option.when(i % 7 != 0)(BigDecimal(i / 10 * 100 - 20000 + i % 10 * 13, 2))
  }

  private def write(
      tpe: ParquetType,
      values: Seq[Option[BigDecimal]] = values,
      options: ParquetWriteOptions = ParquetWriteOptions.default.withRowGroupSize(4 * 1024)
  ): Array[Byte] =
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT32)
      .optional("d", tpe)
      .build()
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, schema, options)
    try values
        .zipWithIndex
        .foreach { (v, i) =>
          w.write(Seq(i, v.orNull))
        }
    finally w.close()
    out.toByteArray

  private def ids(bytes: Array[Byte], f: ParquetFilter, late: Boolean): Seq[Int] =
    val file = Parquet.open(bytes)
    try
      file.lateMaterialization = late
      file.readRows(ParquetReadOptions.default.withFilter(f)).map(_("id").asInstanceOf[Int]).toSeq
    finally
      file.close()

  private def rowGroups(bytes: Array[Byte], f: ParquetFilter): Seq[Int] =
    val file = Parquet.open(bytes)
    try file.selectRowGroups(ParquetReadOptions.default.withRowGroupFilter(f))
    finally file.close()

  /** The file with its footer changed */
  private def withFooter(bytes: Array[Byte])(f: FileMetaData => FileMetaData): Array[Byte] =
    val file   = Parquet.open(bytes)
    val meta   = file.metadata
    val magic  = "PAR1".getBytes("UTF-8")
    val length = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    file.close()
    val data   = bytes.take(bytes.length - 8 - length.getInt(bytes.length - 8))
    val footer = MetadataEncoder.fileMetaData(f(meta))
    val size   = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    size.putInt(footer.length)
    data ++ footer ++ size.array() ++ magic

  for
    (name, tpe) <- Seq("fixed-length" -> fixedLength, "variable-length" -> variableLength)
    dictionary  <- Seq(true, false)
  do
    test(s"compare ${name} decimals exactly (dictionary: ${dictionary})") {
      val options = ParquetWriteOptions.default.withRowGroupSize(4 * 1024)
      val bytes   = write(
        tpe,
        options =
          if dictionary then
            options
          else
            options.noDictionary()
      )
      val file = Parquet.open(bytes)
      (file.numRowGroups > 3) shouldBe true
      file.close()

      val literals = Seq[BigDecimal](
        0,
        BigDecimal("-0.001"),
        BigDecimal("0.001"),
        BigDecimal("1.13"),
        BigDecimal("-2.61"),
        BigDecimal("1.135"),
        BigDecimal("-2.615"),
        BigDecimal("1.27"),
        BigDecimal("1.28"),
        BigDecimal("-1.28"),
        BigDecimal("-1.29"),
        -200,
        200,
        BigDecimal("1e40"),
        BigDecimal("-1e40"),
        BigDecimal("1e999999999"),
        BigDecimal("-1e999999999"),
        BigDecimal("1e-999999999"),
        BigDecimal("1e2147483647"),
        BigDecimal("-1e2147483645")
      )
      val ops = Seq[(String, ParquetFilter.Column => BigDecimal => ParquetFilter, Int => Boolean)](
        ("===", c => c === _, _ == 0),
        ("<", c => c < _, _ < 0),
        ("<=", c => c <= _, _ <= 0),
        (">", c => c > _, _ > 0),
        (">=", c => c >= _, _ >= 0)
      )
      for
        x                <- literals
        (op, f, accepts) <- ops
        late             <- Seq(true, false)
      do
        val expected = values
          .zipWithIndex
          .collect {
            case (Some(v), i) if accepts(v.bigDecimal.compareTo(x.bigDecimal)) =>
              i
          }
        (op, x, ids(bytes, f(col("d"))(x), late)) shouldBe (op, x, expected)
    }

  end for

  test("skip row groups by the bounds of binary decimals") {
    for tpe <- Seq(fixedLength, variableLength) do
      val bytes = write(tpe)
      val file  = Parquet.open(bytes)
      val all   = file.selectRowGroups()
      val stats = file.columnStatistics("d")
      file.close()
      stats.min shouldBe values.flatten.minOption
      stats.max shouldBe values.flatten.maxOption
      rowGroups(bytes, col("d") < -199) shouldBe Seq(all.head)
      rowGroups(bytes, col("d") > 199) shouldBe Seq(all.last)
      rowGroups(bytes, col("d") > 1000) shouldBe Seq.empty
      rowGroups(bytes, col("d") > "1e50") shouldBe Seq.empty
  }

  test("compare values beyond the declared precision, whatever the footer declares") {
    val bytes = write(variableLength, Seq(Some(BigDecimal("12345.67")), Some(BigDecimal(1))))
    for precision <- Seq(3, Int.MaxValue) do
      val file =
        withFooter(bytes) { m =>
          m.copy(schema =
            m.schema
              .map(e =>
                if e.name == "d" then
                  e.copy(logicalType = Some(LogicalType.Decimal(2, precision)))
                else
                  e
              )
          )
        }
      ids(file, col("d") < 100000, late = true) shouldBe Seq(0, 1)
      ids(file, col("d") >= "12345.67", late = true) shouldBe Seq(0)
      ids(file, col("d") === "1e999999999", late = true) shouldBe Seq.empty
  }

  test("ignore the bounds of binary decimals written by Arrow C++ before 4.0.0") {
    // It compared each byte as signed, so 0x80 (1.28) sorted below 0x7f (1.27)
    val sound = write(fixedLength, Seq("1.27", "1.28", "0.05").map(x => Some(BigDecimal(x))))
    def by(name: String, max: String): Array[Byte] =
      withFooter(sound) { m =>
        val bound = Array.fill[Byte](16)(0)
        bound(15) = (BigDecimal(max) * 100).toInt.toByte
        val groups = m
          .rowGroups
          .map(g =>
            g.copy(columns =
              g.columns
                .map(c =>
                  if c.path == Seq("d") then
                    c.copy(statistics = c.statistics.map(_.copy(max = Some(bound))))
                  else
                    c
                )
            )
          )
        m.copy(createdBy = Some(name), rowGroups = groups)
      }
    val old = by("parquet-cpp version 1.5.1-SNAPSHOT", "1.27")
    ids(old, col("d") === "1.28", late = true) shouldBe Seq(1)
    rowGroups(old, col("id") > 2) shouldBe Seq.empty
    val file = Parquet.open(old)
    file.columnStatistics("d").max shouldBe None
    file.columnStatistics("d").numNulls shouldBe Some(0L)
    file.columnStatistics("id").max shouldBe Some(2)
    file.close()

    rowGroups(by("parquet-cpp-arrow version 4.0.0", "1.28"), col("d") > "1.28") shouldBe Seq.empty
  }

  test("ignore deprecated, truncated, and malformed bounds") {
    val file = Parquet.open(write(fixedLength, Seq(Some(BigDecimal(1)), Some(BigDecimal(2)))))
    val rg   = file.rowGroups.head
    def skips(change: Statistics => Statistics): Boolean =
      val columns = rg.columns.map(c => c.copy(statistics = c.statistics.map(change)))
      !ParquetFilter.mayMatch(col("d") > 5, file.schema, rg.copy(columns = columns))
    try
      skips(identity) shouldBe true
      skips(_.copy(isMaxExact = Some(true))) shouldBe true
      skips(_.copy(isLegacyMinMax = true)) shouldBe false
      skips(_.copy(isMaxExact = Some(false))) shouldBe false
      skips(_.copy(isMinExact = Some(false))) shouldBe false
      skips(s => s.copy(max = s.max.map(_.drop(1)))) shouldBe false
      skips(_.copy(max = Some(Array.emptyByteArray))) shouldBe false
    finally
      file.close()
  }

  test("don't pair a deprecated bound with a current one") {
    def bytes(s: String): Array[Byte] = s.getBytes("UTF-8")
    // The deprecated max of "a" and "é" is "a", as bytes were compared signed
    val mixed = MetadataDecoder.statistics(
      TStruct(Map(1 -> bytes("a"), 2 -> bytes("é"), 6 -> bytes("a")))
    )
    mixed.isLegacyMinMax shouldBe false
    mixed.min.map(String(_, "UTF-8")) shouldBe Some("a")
    mixed.max shouldBe None

    val old = MetadataDecoder.statistics(TStruct(Map(1 -> bytes("b"), 2 -> bytes("a"))))
    old.isLegacyMinMax shouldBe true
    old.max.map(String(_, "UTF-8")) shouldBe Some("b")
  }

end WideDecimalFilterTest
