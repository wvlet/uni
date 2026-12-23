package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.arrow.ArrowTestReader.*
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.test.UniTest

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8

/** Batches of an Arrow schema, for ArrowSchemaWriterTest and WriteArrowSamples */
object ArrowSchemaSamples:
  import ArrowType as T

  def field(
      name: String,
      tpe: ArrowType,
      nullable: Boolean = false,
      children: IndexedSeq[ArrowField] = IndexedSeq.empty
  ) = ArrowField(name, tpe, nullable, children)

  val schema = ArrowSchema(
    IndexedSeq(
      field("id", T.Int(64, true)).copy(metadata = Map("origin" -> "engine")),
      field("u8", T.Int(8, false), nullable = true),
      field("u64", T.Int(64, false)),
      field("name", T.Utf8, nullable = true),
      field("ts", T.Timestamp(ArrowTimeUnit.MICROSECOND, Some("Asia/Tokyo"))),
      field("ts_s", T.Timestamp(ArrowTimeUnit.SECOND, None)),
      field("t_s", T.Time(ArrowTimeUnit.SECOND)),
      field("day", T.Date32),
      field("price", T.Decimal(10, 2, 128)),
      field("wide", T.Decimal(18, 0, 256)),
      field("big", T.Decimal(30, 4, 128), nullable = true),
      field("tags", T.List, nullable = true, IndexedSeq(field("item", T.Utf8, nullable = true))),
      field(
        "attrs",
        T.Map(false),
        children = IndexedSeq(
          field(
            "entries",
            T.Struct,
            children = IndexedSeq(field("key", T.Utf8), field("value", T.Int(32, true), true))
          )
        )
      ),
      field("point", T.Struct, children = IndexedSeq(field("x", T.FloatingPoint(64)))),
      field("nothing", T.Null, nullable = true)
    ),
    Map("source" -> "wvlet")
  )

  val n = 3

  private def strings(f: ParquetField, values: Seq[String], nulls: Array[Boolean] = null) =
    val offsets = values.scanLeft(0)(_ + _.getBytes(UTF_8).length).toArray
    BinaryColumn(f, offsets, values.mkString.getBytes(UTF_8), nulls)

  def batch(): ColumnBatch =
    val pq                                           = schema.toParquet
    def f(name: String)                              = pq.field(name).get
    def child(g: ParquetField, i: Int): ParquetField = g
      .asInstanceOf[ParquetField.Group]
      .children(i)
    val bigs     = Seq(BigInt("123456789012345678901234567890"), BigInt(-5), BigInt(0))
    val bigBytes = bigs.map(_.toByteArray)
    val tagsElem = child(child(f("tags"), 0), 0)
    val kv       = child(f("attrs"), 0)
    ColumnBatch(
      n,
      IndexedSeq(
        LongColumn(f("id"), Array(1L, 2L, 3L), null),
        IntColumn(f("u8"), Array(0, 255, 0), Array(false, false, true)),
        LongColumn(f("u64"), Array(-1L, 0L, 7L), null),
        strings(f("name"), Seq("a", "", "ccc"), Array(false, true, false)),
        LongColumn(f("ts"), Array(0L, 1000000L, -1L), null),
        LongColumn(f("ts_s"), Array(1700000000L, 0L, 1L), null),
        IntColumn(f("t_s"), Array(0, 3600, 86399), null),
        IntColumn(f("day"), Array(0, 20000, -1), null),
        LongColumn(f("price"), Array(12345L, -1L, 0L), null),
        LongColumn(f("wide"), Array(-999999999999999999L, 1L, -2L), null),
        BinaryColumn(
          f("big"),
          bigBytes.scanLeft(0)(_ + _.length).toArray,
          bigBytes.flatten.toArray,
          Array(false, false, true)
        ),
        ListColumn(
          f("tags"),
          Array(0, 2, 2, 3),
          strings(tagsElem, Seq("x", "", "z"), Array(false, true, false)),
          Array(false, true, false)
        ),
        MapColumn(
          f("attrs"),
          Array(0, 1, 1, 2),
          strings(child(kv, 0), Seq("k1", "k2")),
          IntColumn(child(kv, 1), Array(10, 0), Array(false, true)),
          null
        ),
        StructColumn(
          f("point"),
          n,
          IndexedSeq(DoubleColumn(child(f("point"), 0), Array(0.5, -1.0, 2.0), null)),
          null
        ),
        IntColumn(f("nothing"), new Array[Int](n), Array.fill(n)(true))
      )
    )

  end batch

  /** Types that no Parquet schema maps to, also inside a list */
  val moreSchema = ArrowSchema(
    IndexedSeq(
      field("ls", T.LargeUtf8, nullable = true),
      field("lb", T.LargeBinary),
      field("sv", T.Utf8View, nullable = true),
      field("bv", T.BinaryView),
      field("short", T.Utf8View),
      field("svs", T.List, children = IndexedSeq(field("item", T.Utf8View, nullable = true))),
      field("d_s", T.Duration(ArrowTimeUnit.SECOND)),
      field("d_ms", T.Duration(ArrowTimeUnit.MILLISECOND), nullable = true),
      field("d_us", T.Duration(ArrowTimeUnit.MICROSECOND)),
      field("d_ns", T.Duration(ArrowTimeUnit.NANOSECOND))
    )
  )

  // 12 bytes fit in a view, 13 don't
  val svValues = Seq("", "twelve bytes", "thirteen byte", "a null row's value", "日本語のテキスト")
  val svNulls  = Array(false, false, false, true, false)

  def moreBatch(): ColumnBatch =
    val pq              = moreSchema.toParquet
    def f(name: String) = pq.field(name).get
    val item            = f("svs")
      .asInstanceOf[ParquetField.Group]
      .children(0)
      .asInstanceOf[ParquetField.Group]
      .children(0)
    ColumnBatch(
      5,
      IndexedSeq(
        strings(f("ls"), svValues, svNulls),
        strings(f("lb"), svValues),
        strings(f("sv"), svValues, svNulls),
        strings(f("bv"), svValues),
        strings(f("short"), Seq("a", "", "b", "c", "d")),
        ListColumn(f("svs"), Array(0, 2, 2, 3, 5, 5), strings(item, svValues, svNulls), null),
        LongColumn(f("d_s"), Array(1L, -1L, 0L, 5L, 6L), null),
        LongColumn(f("d_ms"), Array(1L, 0L, 3L, 4L, 5L), Array(false, true, false, false, false)),
        LongColumn(f("d_us"), Array(1L, 2L, 3L, 4L, Long.MaxValue), null),
        LongColumn(f("d_ns"), Array(Long.MinValue, 2L, 3L, 4L, 5L), null)
      )
    )

end ArrowSchemaSamples

class ArrowSchemaWriterTest extends UniTest:
  import ArrowType as T
  import ArrowSchemaSamples.*

  private val expectedRows: Seq[Map[String, Any]] = Seq(
    Map(
      "id"      -> BigInt(1),
      "u8"      -> BigInt(0),
      "u64"     -> ((BigInt(1) << 64) - 1),
      "name"    -> "a",
      "ts"      -> BigInt(0),
      "ts_s"    -> BigInt(1700000000L),
      "t_s"     -> BigInt(0),
      "day"     -> BigInt(0),
      "price"   -> BigInt(12345),
      "wide"    -> BigInt(-999999999999999999L),
      "big"     -> BigInt("123456789012345678901234567890"),
      "tags"    -> Seq("x", null),
      "attrs"   -> Map("k1" -> BigInt(10)),
      "point"   -> Map("x" -> 0.5),
      "nothing" -> null
    ),
    Map(
      "id"      -> BigInt(2),
      "u8"      -> BigInt(255),
      "u64"     -> BigInt(0),
      "name"    -> null,
      "ts"      -> BigInt(1000000),
      "ts_s"    -> BigInt(0),
      "t_s"     -> BigInt(3600),
      "day"     -> BigInt(20000),
      "price"   -> BigInt(-1),
      "wide"    -> BigInt(1),
      "big"     -> BigInt(-5),
      "tags"    -> null,
      "attrs"   -> Map.empty,
      "point"   -> Map("x" -> -1.0),
      "nothing" -> null
    ),
    Map(
      "id"      -> BigInt(3),
      "u8"      -> null,
      "u64"     -> BigInt(7),
      "name"    -> "ccc",
      "ts"      -> BigInt(-1),
      "ts_s"    -> BigInt(1),
      "t_s"     -> BigInt(86399),
      "day"     -> BigInt(-1),
      "price"   -> BigInt(0),
      "wide"    -> BigInt(-2),
      "big"     -> null,
      "tags"    -> Seq("z"),
      "attrs"   -> Map("k2" -> null),
      "point"   -> Map("x" -> 2.0),
      "nothing" -> null
    )
  )

  test("write batches of an Arrow schema as given") {
    val r = readStream(Arrow.toStreamBytes(schema, Seq(batch(), batch())))
    r.metadata shouldBe Map("source" -> "wvlet")
    r.fields.map(_.name) shouldBe schema.fields.map(_.name)
    r.field("id").metadata shouldBe Map("origin" -> "engine")
    r.field("ts").params("timezone") shouldBe Some("Asia/Tokyo")
    r.field("ts_s").params("timezone") shouldBe None
    r.field("ts_s").params("unit") shouldBe 0
    r.field("t_s").params shouldBe Map("unit" -> 0, "bitWidth" -> 32)
    r.field("wide").params("bitWidth") shouldBe 256
    r.field("tags").children.map(_.name) shouldBe Seq("item")
    r.field("u8").params shouldBe Map("bitWidth" -> 8, "isSigned" -> false)
    r.rows shouldBe expectedRows ++ expectedRows
  }

  test("write a file of an Arrow schema") {
    val r = readFile(Arrow.toFileBytes(schema, Seq(batch())))
    r.rows shouldBe expectedRows
  }

  for codec <- ArrowCompression.values.toSeq do
    test(s"write large, view, and duration columns with ${codec}") {
      val r = readStream(
        Arrow.toStreamBytes(
          moreSchema,
          Seq(moreBatch(), moreBatch()),
          ArrowWriteOptions.default.withCompression(codec)
        )
      )
      r.field("ls").typeName shouldBe "LargeUtf8"
      r.field("lb").typeName shouldBe "LargeBinary"
      r.field("sv").typeName shouldBe "Utf8View"
      r.field("bv").typeName shouldBe "BinaryView"
      Seq("d_s", "d_ms", "d_us", "d_ns").map(r.field(_).params("unit")) shouldBe Seq(0, 1, 2, 3)
      val expected = svValues
        .zip(svNulls)
        .map((s, isNull) =>
          if isNull then
            null
          else
            s
        )
      val hex = svValues.map(s =>
        val b = s.getBytes(UTF_8)
        Hex.of(b, 0, b.length)
      )
      for b <- r.batches do
        b.rows.map(_("ls")) shouldBe expected
        b.rows.map(_("sv")) shouldBe expected
        b.rows.map(_("lb")) shouldBe hex
        b.rows.map(_("bv")) shouldBe hex
        b.rows.map(_("svs")) shouldBe
          Seq(expected.take(2), Seq.empty, Seq(expected(2)), expected.drop(3), Seq.empty)
        b.rows.map(_("d_ms")) shouldBe Seq(BigInt(1), null, BigInt(3), BigInt(4), BigInt(5))
    }

  end for

  test("merge schema metadata with the metadata option") {
    val bytes = Arrow.toStreamBytes(
      schema,
      Seq.empty,
      ArrowWriteOptions.default.withMetadata(Map("query" -> "q1"))
    )
    readStream(bytes).metadata shouldBe Map("source" -> "wvlet", "query" -> "q1")
  }

  for
    codec  <- ArrowCompression.values.toSeq
    format <- Seq("stream", "file")
  do
    test(s"align ${format} buffers to 64 bytes with ${codec}") {
      val options = ArrowWriteOptions.default.withCompression(codec).withAlignment(64)
      val bytes   =
        if format == "stream" then
          Arrow.toStreamBytes(schema, Seq(batch(), batch()), options)
        else
          Arrow.toFileBytes(schema, Seq(batch(), batch()), options)
      val r =
        if format == "stream" then
          readStream(bytes)
        else
          readFile(bytes)
      r.rows shouldBe expectedRows ++ expectedRows
      val starts = r.batches.flatMap(_.bufferStarts)
      starts.nonEmpty shouldBe true
      starts.filter(_ % 64 != 0) shouldBe Seq.empty
    }

  test("keep 8-byte padding by default") {
    val default = Arrow.toStreamBytes(schema, Seq(batch()))
    val aligned = Arrow.toStreamBytes(
      schema,
      Seq(batch()),
      ArrowWriteOptions.default.withAlignment(64)
    )
    (default.length < aligned.length) shouldBe true
    readStream(default).batches.flatMap(_.bufferStarts).exists(_ % 64 != 0) shouldBe true
  }

  test("reject alignments other than 8 and 64") {
    val e = intercept[IllegalArgumentException] {
      Arrow.newStreamWriter(
        ByteArrayOutputStream(),
        schema,
        ArrowWriteOptions.default.withAlignment(16)
      )
    }
    e.getMessage shouldContain "8 or 64"
  }

  private def rejected(f: ArrowField, message: String): Unit =
    val out = ByteArrayOutputStream()
    val e   = intercept[ArrowException] {
      Arrow.newStreamWriter(out, ArrowSchema(IndexedSeq(f)))
    }
    e.getMessage shouldContain message
    out.size() shouldBe 0

  test("reject Arrow fields that no vector holds before writing anything") {
    rejected(field("iv", T.IntervalMonthDayNano), "interval(month_day_nano)")
    rejected(field("i", T.Int(12, true)), "bit width 12")
    rejected(field("d", T.Decimal(39, 0, 128)), "precision must be 1 to 38")
    rejected(field("d", T.Decimal(10, 11, 128)), "scale must be 0 to 10")
    rejected(field("l", T.List), "needs 1 child fields")
    rejected(field("s", T.Struct), "at least one field")
    rejected(field("i", T.Int(32, true), children = IndexedSeq(field("c", T.Bool))), "no child")
    rejected(
      field(
        "m",
        T.Map(false),
        children = IndexedSeq(
          field(
            "entries",
            T.Struct,
            children = IndexedSeq(field("key", T.Utf8, true), field("value", T.Utf8))
          )
        )
      ),
      "map keys must not be nullable"
    )
    rejected(
      field(
        "p",
        T.Struct,
        children = IndexedSeq(field("x", T.Bool), field("y", T.IntervalMonthDayNano))
      ),
      "column p.y"
    )
  }

  test("write null-typed list elements declared non-nullable") {
    val s = ArrowSchema(IndexedSeq(field("l", T.List, children = IndexedSeq(field("e", T.Null)))))
    val f = s.toParquet.fields(0)
    val elem  = f.asInstanceOf[ParquetField.Group].children(0).asInstanceOf[ParquetField.Group]
    val batch = ColumnBatch(
      1,
      IndexedSeq(
        ListColumn(
          f,
          Array(0, 2),
          IntColumn(elem.children(0), new Array[Int](2), Array(true, true)),
          null
        )
      )
    )
    readStream(Arrow.toStreamBytes(s, Seq(batch))).rows shouldBe Seq(Map("l" -> Seq(null, null)))
  }

  test("reject duplicate column names") {
    val e = intercept[ArrowException] {
      ArrowSchema(IndexedSeq(field("a", T.Bool), field("a", T.Utf8))).toParquet
    }
    e.getMessage shouldContain "duplicate"
  }

  test("reject a vector of the wrong kind before writing anything") {
    val s   = ArrowSchema(IndexedSeq(field("x", T.Int(64, true))))
    val out = ByteArrayOutputStream()
    val w   = Arrow.newStreamWriter(out, s)
    intercept[ArrowException] {
      w.write(ColumnBatch(1, IndexedSeq(IntColumn(s.toParquet.fields(0), Array(1), null))))
    }
    out.size() shouldBe 0
  }

end ArrowSchemaWriterTest
