package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.arrow.ArrowTestReader.*
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.io.FileSystemInit
import wvlet.uni.json.JSON
import wvlet.uni.test.UniTest

import java.io.ByteArrayInputStream

class ArrowReaderTest extends UniTest:
  import ArrowSamples.*
  FileSystemInit.init()

  private case class Read(schema: ArrowSchema, batches: Seq[ColumnBatch], eos: Boolean)

  private def readStreamBytes(bytes: Array[Byte]): Read =
    val r = Arrow.openStream(ByteArrayInputStream(bytes))
    try
      val bs = r.readBatches().toList
      Read(r.schema, bs, r.sawEndOfStream)
    finally
      r.close()

  private def readFileBytes(bytes: Array[Byte]): Read =
    val f = Arrow.openFile(bytes)
    try Read(f.schema, f.readBatches().toList, true)
    finally f.close()

  /** Rows as the independent test reader decodes them, after Uni writes the batches back */
  private def rowsOf(r: Read): IndexedSeq[Map[String, Any]] =
    ArrowTestReader.readStream(Arrow.toStreamBytes(r.schema, r.batches)).rows

  private val options = Seq(
    "default" -> ArrowWriteOptions.default,
    "zstd"    -> ArrowWriteOptions.default.withCompression(ArrowCompression.ZSTD),
    "lz4"     -> ArrowWriteOptions.default.withCompression(ArrowCompression.LZ4_FRAME),
    "aligned" -> ArrowWriteOptions.default.withAlignment(64)
  )

  for (name, opts) <- options do
    test(s"read back a ${name} stream byte for byte") {
      val bytes = Arrow.toStreamBytes(parquet.schema, batches(), opts)
      val r     = readStreamBytes(bytes)
      r.eos shouldBe true
      r.schema shouldBe ArrowSchema.fromParquet(parquet.schema)
      r.batches.map(_.numRows) shouldBe Seq(128, 128, 44)
      Arrow.toStreamBytes(r.schema, r.batches, opts).toSeq shouldBe bytes.toSeq
    }

    test(s"read back a ${name} file byte for byte") {
      val bytes = Arrow.toFileBytes(parquet.schema, batches(), opts)
      val f     = Arrow.openFile(bytes)
      try
        f.numBatches shouldBe 3
        f.readBatch(2).numRows shouldBe 44
        Arrow.toFileBytes(f.schema, f.readBatches(), opts).toSeq shouldBe bytes.toSeq
      finally
        f.close()
    }

  test("read an Arrow schema's batches as the vectors it was written from") {
    import ArrowSchemaSamples.*
    val bytes = Arrow.toStreamBytes(schema, Seq(batch(), batch()))
    val r     = readStreamBytes(bytes)
    r.schema shouldBe schema
    Arrow.toStreamBytes(r.schema, r.batches).toSeq shouldBe bytes.toSeq
    val b = r.batches.head
    b.column("name").getValue(0) shouldBe "a"
    b.column("name").isNull(1) shouldBe true
    b.column("id") shouldMatch { case _: LongColumn =>
    }
    b.column("u8") shouldMatch { case _: IntColumn =>
    }
    b.column("big") shouldMatch { case _: BinaryColumn =>
    }
    b.column("big").getValue(0) shouldBe BigDecimal("12345678901234567890123456.7890")
    b.column("tags").getValue(0) shouldBe Seq("x", null)
    b.column("nothing").isNull(2) shouldBe true
  }

  test("read legacy and converted Parquet types") {
    val names = typesSchema.fields.map(_.name).filterNot(_ == "ival")
    val bytes = Arrow.toStreamBytes(typesSchema.select(names*), Seq(typesBatch.select(names*)))
    val r     = readStreamBytes(bytes)
    Arrow.toStreamBytes(r.schema, r.batches).toSeq shouldBe bytes.toSeq
  }

  test("reject interval(month_day_nano), which no vector holds") {
    val e = intercept[ArrowException] {
      readStreamBytes(Arrow.toStreamBytes(typesSchema, Seq(typesBatch)))
    }
    e.getMessage shouldContain "interval(month_day_nano)"
  }

  test("read and write decimal32 and decimal64") {
    val s = ArrowSchema(
      IndexedSeq(
        ArrowField("d32", ArrowType.Decimal(9, 2, 32), nullable = true),
        ArrowField("d64", ArrowType.Decimal(18, 4, 64), nullable = false)
      )
    )
    val pq    = s.toParquet
    val batch = ColumnBatch(
      2,
      IndexedSeq(
        LongColumn(pq.fields(0), Array(123456789L, 0L), Array(false, true)),
        LongColumn(pq.fields(1), Array(-999999999999999999L, 5L), null)
      )
    )
    val bytes = Arrow.toStreamBytes(s, Seq(batch))
    ArrowTestReader.readStream(bytes).rows shouldBe
      Seq(
        Map("d32" -> BigInt(123456789), "d64" -> BigInt(-999999999999999999L)),
        Map("d32" -> null, "d64"              -> BigInt(5))
      )
    val r = readStreamBytes(bytes)
    r.schema shouldBe s
    r.batches.head.column("d32").getValue(0) shouldBe BigDecimal("1234567.89")
    val tooWide = ColumnBatch(
      1,
      IndexedSeq(
        LongColumn(pq.fields(0), Array(1L << 40), null),
        LongColumn(pq.fields(1), Array(0L), null)
      )
    )
    intercept[ArrowException] {
      Arrow.toStreamBytes(s, Seq(tooWide))
    }.getMessage shouldContain "does not fit in decimal32"
  }

  // Numbers as doubles: Scala.js prints 2.0 as 2, and integers in these files are strings
  private def json(text: String): JSON.JSONValue = numbersAsDoubles(JSON.parse(text))

  private def numbersAsDoubles(v: JSON.JSONValue): JSON.JSONValue =
    v match
      case JSON.JSONLong(l) =>
        JSON.JSONDouble(l.toDouble)
      case JSON.JSONArray(a) =>
        JSON.JSONArray(a.map(numbersAsDoubles))
      case JSON.JSONObject(kv) =>
        JSON.JSONObject(kv.map((k, x) => k -> numbersAsDoubles(x)))
      case other =>
        other

  for name <- Seq(
      "datetime.arrows",
      "nested.arrows",
      "nested-zstd.arrows",
      "nested-lz4.arrow",
      "sliced.arrows",
      "large.arrows",
      "views.arrows",
      "views-zstd.arrow",
      "views-unused-zstd.arrows",
      "durations.arrows",
      "decimals.arrow",
      "gpu-result.arrows"
    )
  do
    test(s"read ${name} as pyarrow wrote it") {
      val bytes = ArrowTestFiles.bytes(s"pyarrow/${name}")
      val r     =
        if name.endsWith(".arrow") then
          readFileBytes(bytes)
        else
          readStreamBytes(bytes)
      val expected = json(String(ArrowTestFiles.bytes(s"pyarrow/${name}.json"), "UTF-8"))
      val actual   = json(rowsOf(r).map(WriteArrowSamples.toJson).mkString("[", ",", "]"))
      actual shouldBe expected
    }

  for (name, opts) <- options do
    test(s"read back large, view, and duration columns of a ${name} stream byte for byte") {
      import ArrowSchemaSamples.*
      val bytes = Arrow.toStreamBytes(moreSchema, Seq(moreBatch(), moreBatch()), opts)
      val r     = readStreamBytes(bytes)
      r.schema shouldBe moreSchema
      Arrow.toStreamBytes(r.schema, r.batches, opts).toSeq shouldBe bytes.toSeq
      r.batches.head.column("sv").getValue(4) shouldBe svValues(4)
      r.batches.head.column("sv").isNull(3) shouldBe true
    }

  test("reject views that point outside their data") {
    val s     = ArrowSchema(IndexedSeq(ArrowField("v", ArrowType.Utf8View, nullable = false)))
    val value = "a value over 12 bytes"
    val batch = ColumnBatch(
      1,
      IndexedSeq(
        BinaryColumn(s.toParquet.fields(0), Array(0, value.length), value.getBytes("UTF-8"), null)
      )
    )
    val bytes = Arrow.toStreamBytes(s, Seq(batch))
    // The view starts with the length and the first 4 bytes of the value
    val view = bytes.indexOfSlice(
      Array[Byte](value.length.toByte, 0, 0, 0) ++ value.take(4).getBytes
    )
    readStreamBytes(bytes).batches.head.column("v").getValue(0) shouldBe value
    // Its length, buffer index, and offset
    for
      at <- Seq(view, view + 8, view + 12)
      v  <- Seq(100.toByte, -1.toByte)
    do
      val b = bytes.clone()
      java
        .util
        .Arrays
        .fill(
          b,
          at,
          at + 4,
          if v < 0 then
            v
          else
            0.toByte
        )
      b(at) = v
      intercept[ArrowException](readStreamBytes(b))
  }

  test("limit the memory of views that share a value") {
    val s       = ArrowSchema(IndexedSeq(ArrowField("v", ArrowType.BinaryView, nullable = false)))
    val rows    = 600
    val value   = Array.fill[Byte](1 << 20)(7)
    val offsets = Array.fill(rows + 1)(value.length)
    offsets(0) = 0
    val bytes = Arrow.toStreamBytes(
      s,
      Seq(ColumnBatch(rows, IndexedSeq(BinaryColumn(s.toParquet.fields(0), offsets, value, null))))
    )
    val view = bytes.indexOfSlice(Array[Byte](0, 0, 16, 0, 7, 7, 7, 7))
    // Point the first n rows to the one value
    def share(n: Int): Array[Byte] =
      val b = bytes.clone()
      (1 until n).foreach(i => System.arraycopy(bytes, view, b, view + 16 * i, 16))
      b
    val shared = readStreamBytes(share(3)).batches.head.column("v")
    shared.getValue(2).asInstanceOf[Array[Byte]].length shouldBe value.length
    intercept[ArrowException] {
      readStreamBytes(share(rows))
    }.getMessage shouldContain "column v"
  }

  test("read large strings and binaries") {
    val r = readStreamBytes(ArrowTestFiles.bytes("pyarrow/large.arrows"))
    r.schema.field("ls").get.tpe shouldBe ArrowType.LargeUtf8
    r.schema.field("lb").get.tpe shouldBe ArrowType.LargeBinary
    r.batches.head.column("ls").getValue(2) shouldBe "ccc"
  }

  test("read a cuDF-shaped result into Scala values") {
    val r = readStreamBytes(ArrowTestFiles.bytes("pyarrow/gpu-result.arrows"))
    r.schema.field("amount").get.tpe shouldBe ArrowType.Decimal(38, 2, 128)
    r.schema.field("at").get.tpe shouldBe ArrowType.Timestamp(ArrowTimeUnit.MICROSECOND, None)
    val b = r.batches.head
    b.column("name").getValue(0) shouldBe "alpha"
    b.column("amount").getValue(0) shouldBe BigDecimal("12.34")
    b.column("amount").getValue(2) shouldBe BigDecimal("-0.50")
    b.column("day").getValue(0) shouldBe java.time.LocalDate.of(2026, 1, 2)
    b.column("n") shouldMatch { case _: LongColumn =>
    }
  }

  private def golden(name: String): Array[Byte] = ArrowTestFiles.bytes(s"arrow-testing/${name}")

  for name <- Seq(
      "generated_primitive.stream",
      "generated_null.stream",
      "generated_map.stream",
      "generated_zstd.stream",
      "generated_lz4.stream",
      "generated_uncompressible_zstd.stream",
      "generated_uncompressible_lz4.stream",
      "generated_primitive.arrow_file",
      "generated_map.arrow_file",
      "generated_zstd.arrow_file",
      "generated_lz4.arrow_file"
    )
  do
    test(s"read ${name} as the test reader does") {
      val bytes = golden(name)
      if name.endsWith(".stream") then
        rowsOf(readStreamBytes(bytes)) shouldBe ArrowTestReader.readStream(bytes).rows
      else
        rowsOf(readFileBytes(bytes)) shouldBe ArrowTestReader.readFile(bytes).rows
    }

  test("read generated_decimal.stream, whose values exceed their precision") {
    val bytes = golden("generated_decimal.stream")
    val r     = readStreamBytes(bytes)
    val rows  =
      for
        b <- r.batches
        i <- 0 until b.numRows
      yield b
        .columns
        .map { c =>
          c.name -> (
            if c.isNull(i) then
              null
            else
              c match
                case l: LongColumn =>
                  BigInt(l.values(i))
                case d: BinaryColumn =>
                  BigInt(d.data.slice(d.offsets(i), d.offsets(i + 1)))
                case other =>
                  fail(s"unexpected ${other}")
          )
        }
        .toMap
    rows shouldBe ArrowTestReader.readStream(bytes).rows
    // As pyarrow's full validation does
    intercept[ArrowException](rowsOf(r)).getMessage shouldContain
      "holds the unscaled value 12810, which does not fit in decimal128(3, 2)"
  }

  test("name unsupported columns of Arrow C++ files") {
    intercept[ArrowException] {
      readStreamBytes(golden("generated_datetime.stream"))
    }.getMessage shouldContain "date64"
    intercept[ArrowException] {
      readFileBytes(golden("generated_nested.arrow_file"))
    }.getMessage shouldContain "fixed_size_list"
  }

  test("read a stream cut short as the batches it holds") {
    val bytes = Arrow.toStreamBytes(parquet.schema, batches())
    val r     = readStreamBytes(bytes.dropRight(8))
    r.eos shouldBe false
    r.batches.size shouldBe 3
  }

  test("reject streams without the continuation marker") {
    val bytes  = Arrow.toStreamBytes(parquet.schema, Seq.empty)
    val legacy = bytes.drop(4)
    intercept[ArrowException] {
      readStreamBytes(legacy)
    }.getMessage shouldContain "continuation marker"
  }

  private def readsOrRejects(read: => Unit): Unit =
    try
      read
    catch
      case _: ArrowException =>

  test("read or reject every truncation of a stream") {
    import ArrowSchemaSamples.*
    val bytes = Arrow.toStreamBytes(schema, Seq(batch(), batch()))
    for n <- 0 until bytes.length do
      readsOrRejects(readStreamBytes(bytes.take(n)))
  }

  test("read or reject corrupted streams and files") {
    import ArrowSchemaSamples.*
    val rnd = scala.util.Random(42)
    for
      file   <- Seq(false, true)
      codec  <- ArrowCompression.values
      (s, b) <- Seq((schema, batch()), (moreSchema, moreBatch()))
    do
      val opts  = ArrowWriteOptions.default.withCompression(codec)
      val bytes =
        if file then
          Arrow.toFileBytes(s, Seq(b, b), opts)
        else
          Arrow.toStreamBytes(s, Seq(b, b), opts)
      for _ <- 0 until 300 do
        val b = bytes.clone()
        for _ <- 0 to rnd.nextInt(3) do
          b(rnd.nextInt(b.length)) = rnd.nextInt(256).toByte
        readsOrRejects {
          if file then
            readFileBytes(b)
          else
            readStreamBytes(b)
        }
  }

end ArrowReaderTest
