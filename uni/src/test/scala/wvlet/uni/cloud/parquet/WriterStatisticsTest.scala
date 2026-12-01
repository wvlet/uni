package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.test.UniTest

/**
  * The min and max that the writer records in the footer. Uni doesn't filter by some of these types
  * (FLOAT16 for one), so reading the file back can't show a wrong bound: other engines trust them.
  */
class WriterStatisticsTest extends UniTest:
  import LogicalType.*
  import PhysicalType.*

  private def bytesOf(hex: String): Array[Byte] =
    hex.grouped(2).map(java.lang.Integer.parseInt(_, 16).toByte).toArray

  private def hexOf(b: Array[Byte]): String = b.map(x => f"${x & 0xff}%02x").mkString

  private def write(tpe: ParquetType, options: ParquetWriteOptions)(
      vector: ParquetField => ColumnVector
  ): (Option[String], Option[String], Option[Long]) =
    val schema = ParquetSchema.builder("t").optional("x", tpe).build()
    val v      = vector(schema.field("x").get)
    val out    = java.io.ByteArrayOutputStream()
    val w      = Parquet.newBatchWriter(out, schema, options)
    try w.write(ColumnBatch(v.size, IndexedSeq(v)))
    finally w.close()
    val f = Parquet.open(out.toByteArray)
    try
      val s = f.rowGroups.head.columns.head.statistics.get
      (s.min.map(hexOf), s.max.map(hexOf), s.nullCount)
    finally
      f.close()

  /** The (min, max, null count) of a column, which must not depend on the dictionary */
  private def stats(tpe: ParquetType)(vector: ParquetField => ColumnVector) =
    val a = write(tpe, ParquetWriteOptions.default)(vector)
    val b = write(tpe, ParquetWriteOptions.default.noDictionary())(vector)
    a shouldBe b
    a

  /** Binary values as hex, with a null for each empty option */
  private def binary(tpe: ParquetType, values: Option[String]*) =
    stats(tpe) { field =>
      val bytes = values.map(_.map(bytesOf).getOrElse(Array.emptyByteArray))
      BinaryColumn(
        field,
        bytes.scanLeft(0)(_ + _.length).toArray,
        bytes.flatten.toArray,
        values.map(_.isEmpty).toArray
      )
    }

  private def fixed(len: Int, lt: LogicalType) = ParquetType.Primitive(
    FIXED_LEN_BYTE_ARRAY,
    Some(lt),
    len
  )

  private def bytes(lt: LogicalType) = ParquetType.Primitive(BYTE_ARRAY, Some(lt))

  private val float16 = fixed(2, Float16)

  private def halves(hex: String*) = binary(float16, hex.map(Option(_))*)

  test("compare FLOAT16 numerically") {
    // 1.0, 5.0, 0.1, 1.1, whose little-endian bytes order differently
    halves("003c", "0045", "662e", "663c") shouldBe (Some("662e"), Some("0045"), Some(0L))
    // -1.0, -5.0, 2.0
    halves("00bc", "00c5", "0040") shouldBe (Some("00c5"), Some("0040"), Some(0L))
    // Infinities, and the smallest and largest subnormals of each sign
    halves("007c", "00fc", "0100") shouldBe (Some("00fc"), Some("007c"), Some(0L))
    halves("0100", "ff03", "0180", "ff83") shouldBe (Some("ff83"), Some("ff03"), Some(0L))
  }

  test("skip FLOAT16 NaN and count its nulls") {
    halves("007e", "003c", "00fe", "0045", "017c") shouldBe (Some("003c"), Some("0045"), Some(0L))
    halves("007e", "ff7f") shouldBe (None, None, Some(0L))
    binary(float16, None, Some("003c"), None) shouldBe (Some("003c"), Some("003c"), Some(2L))
  }

  test("write FLOAT16 zero bounds as -0.0 and +0.0") {
    halves("0000") shouldBe (Some("0080"), Some("0000"), Some(0L))
    halves("0080") shouldBe (Some("0080"), Some("0000"), Some(0L))
    halves("0000", "003c") shouldBe (Some("0080"), Some("003c"), Some(0L))
    halves("00bc", "0080") shouldBe (Some("00bc"), Some("0000"), Some(0L))
  }

  test("write a null count and no bounds for binary types without a defined order") {
    // Values of at most 64 bytes, as longer bounds are left out for every type
    val point = "0101000000" + "000000000000f03f" + "0000000000000040"
    val types = Seq(
      fixed(12, Timestamp(true, TimeUnit.NANOS)) -> ("01" * 12),
      fixed(12, Interval)                        -> ("02" * 12),
      bytes(Geometry(None))                      -> point,
      bytes(Geography(None, None))               -> point,
      bytes(Other(99))                           -> "0102",
      // Annotations on a physical type or length they don't belong to
      fixed(4, Float16)                       -> "0000803f",
      fixed(8, Uuid)                          -> ("01" * 8),
      fixed(4, Integer(32, true))             -> "01000000",
      bytes(Timestamp(true, TimeUnit.MICROS)) -> "0100000000000000",
      bytes(Date)                             -> "01000000"
    )
    val written = types.map((tpe, value) => tpe -> binary(tpe, Some(value), None))
    written shouldBe types.map((tpe, _) => tpe -> (None, None, Some(1L)))
  }

  test("write no bounds for integers with an annotation that doesn't belong to them") {
    Seq(Integer(64, false), Timestamp(true, TimeUnit.MILLIS), Float16, Other(99)).foreach { lt =>
      val tpe = ParquetType.Primitive(INT32, Some(lt))
      (lt, stats(tpe)(IntColumn(_, Array(1, -1), null))) shouldBe (lt, (None, None, Some(0L)))
    }
    Seq(Integer(32, false), Date, Time(true, TimeUnit.MILLIS), Other(99)).foreach { lt =>
      val tpe = ParquetType.Primitive(INT64, Some(lt))
      (lt, stats(tpe)(LongColumn(_, Array(1L, -1L), null))) shouldBe (lt, (None, None, Some(0L)))
    }
  }

  test("keep the bounds of types with a defined order") {
    // Unsigned bytes
    Seq(ParquetType.BINARY, ParquetType.STRING, ParquetType.ENUM, ParquetType.JSON, bytes(Bson))
      .foreach { tpe =>
        (tpe, binary(tpe, Some("7f"), Some("80ff"), Some("01"))) shouldBe
          (tpe, (Some("01"), Some("80ff"), Some(0L)))
      }
    binary(ParquetType.fixed(2), Some("7f00"), Some("8000")) shouldBe
      (Some("7f00"), Some("8000"), Some(0L))
    binary(ParquetType.UUID, Some("7f" * 16), Some("80" * 16)) shouldBe
      (Some("7f" * 16), Some("80" * 16), Some(0L))
    // Big-endian two's complement: -1 < 1 < 256
    binary(bytes(Decimal(0, 5)), Some("01"), Some("ff"), Some("0100")) shouldBe
      (Some("ff"), Some("0100"), Some(0L))
    binary(fixed(2, Decimal(0, 4)), Some("0001"), Some("ffff"), Some("0100")) shouldBe
      (Some("ffff"), Some("0100"), Some(0L))
    // Integers
    val signed   = (Some("ffffffff"), Some("01000000"), Some(0L))
    val unsigned = (Some("01000000"), Some("ffffffff"), Some(0L))
    Seq(
      ParquetType.INT8                                       -> signed,
      ParquetType.INT32                                      -> signed,
      ParquetType.DATE                                       -> signed,
      ParquetType.TIME_MILLIS                                -> signed,
      ParquetType.decimal(9, 2)                              -> signed,
      ParquetType.Primitive(INT32, Some(Integer(32, false))) -> unsigned
    ).foreach { (tpe, expected) =>
      (tpe, stats(tpe)(IntColumn(_, Array(1, -1), null))) shouldBe (tpe, expected)
    }
    Seq(
      ParquetType.INT64,
      ParquetType.TIMESTAMP_NANOS,
      ParquetType.TIME_MICROS,
      ParquetType.decimal(18, 2)
    ).foreach { tpe =>
      (tpe, stats(tpe)(LongColumn(_, Array(1L, -1L), null))) shouldBe
        (tpe, (Some("ff" * 8), Some("01" + "00" * 7), Some(0L)))
    }
  }

end WriterStatisticsTest
