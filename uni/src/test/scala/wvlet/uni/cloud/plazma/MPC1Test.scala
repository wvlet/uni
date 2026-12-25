package wvlet.uni.cloud.plazma

import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.msgpack.impl.PureScalaBufferPacker
import wvlet.uni.msgpack.spi.Value
import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.test.UniTest

import java.time.Instant
import scala.collection.immutable.ListMap

object MPC1TestFiles:
  private val roots = Seq(
    "uni/src/test/resources/plazma",
    "src/test/resources/plazma",
    "../src/test/resources/plazma",
    "../../uni/src/test/resources/plazma"
  )

  def bytes(name: String): Array[Byte] =
    val path = roots
      .map(r => IOPath.parse(s"${r}/${name}"))
      .find(FileSystem.exists)
      .getOrElse(
        throw IllegalArgumentException(
          s"Test file ${name} not found from ${FileSystem.currentDirectory}"
        )
      )
    FileSystem.readBytes(path)

class MPC1Test extends UniTest:
  FileSystemInit.init()

  private def canWriteGzip: Boolean = !FileSystem.isBrowser

  private def row(kv: (String, Value)*): MapValue = MapValue(
    ListMap.from(kv.map((k, v) => (StringValue(k): Value) -> v))
  )

  private def block(f: PureScalaBufferPacker => Unit): Array[Byte] =
    val pk = PureScalaBufferPacker()
    f(pk)
    pk.toByteArray

  test("typed reads match the values of every lineitem column") {
    val file  = MPC1.open(MPC1TestFiles.bytes("lineitem.mpc1"))
    val types = file.columnNames.map(n => n -> file.columnType(n)).toMap
    types("time") shouldBe MPC1ColumnType.LONG
    types("l_orderkey") shouldBe MPC1ColumnType.LONG
    types("l_extendedprice") shouldBe MPC1ColumnType.DOUBLE
    types("l_comment") shouldBe MPC1ColumnType.STRING
    types("l_dummy") shouldBe MPC1ColumnType.NIL
    for name <- file.columnNames do
      val expected = file.readColumn(name).toIndexedSeq
      val vector   =
        types(name) match
          case MPC1ColumnType.LONG | MPC1ColumnType.NIL =>
            file.readLongs(name)
          case MPC1ColumnType.DOUBLE =>
            file.readDoubles(name)
          case MPC1ColumnType.BOOLEAN =>
            file.readBooleans(name)
          case MPC1ColumnType.STRING =>
            file.readStrings(name)
          case MPC1ColumnType.BINARY =>
            file.readBinaries(name)
          case MPC1ColumnType.ANY =>
            fail(s"column ${name} has mixed types")
      vector.name shouldBe name
      vector.size shouldBe 1876
      for i <- expected.indices do
        val actual = vector.getValue(i)
        expected(i) match
          case NilValue =>
            vector.isNull(i) shouldBe true
          case LongValue(x) if types(name) == MPC1ColumnType.DOUBLE =>
            actual shouldBe x.toDouble
          case LongValue(x) =>
            actual shouldBe x
          case DoubleValue(x) =>
            actual shouldBe x
          case BooleanValue(x) =>
            actual shouldBe x
          case StringValue(x) =>
            actual shouldBe x
          case BinaryValue(x) =>
            actual shouldMatch { case a: Array[Byte] =>
              a.toSeq shouldBe x.toSeq
            }
          case other =>
            fail(s"unexpected value ${other} in column ${name}")
    end for
  }

  test("probe column types from format bytes") {
    def typeOf(f: PureScalaBufferPacker => Unit) = MPC1Decoder.columnType(block(f))
    typeOf(_ => ()) shouldBe MPC1ColumnType.NIL
    typeOf(_.packNil.packNil) shouldBe MPC1ColumnType.NIL
    typeOf(_.packLong(1).packNil.packLong(Long.MaxValue)) shouldBe MPC1ColumnType.LONG
    typeOf(_.packDouble(1.5).packNil) shouldBe MPC1ColumnType.DOUBLE
    typeOf(_.packLong(1).packFloat(2.5f)) shouldBe MPC1ColumnType.DOUBLE
    typeOf(_.packBoolean(true).packNil) shouldBe MPC1ColumnType.BOOLEAN
    typeOf(_.packString("a").packNil) shouldBe MPC1ColumnType.STRING
    typeOf(_.packBinaryHeader(1).writePayload(Array[Byte](1))) shouldBe MPC1ColumnType.BINARY
    typeOf(_.packString("a").packBinaryHeader(0)) shouldBe MPC1ColumnType.BINARY
    typeOf(_.packLong(1).packString("a")) shouldBe MPC1ColumnType.ANY
    typeOf(_.packBoolean(true).packLong(1)) shouldBe MPC1ColumnType.ANY
    typeOf(_.packLong(1).packArrayHeader(1).packLong(2)) shouldBe MPC1ColumnType.ANY
  }

  test("decode timestamps") {
    val times = Seq(
      Instant.EPOCH,                                   // 4 bytes
      Instant.parse("2026-12-23T01:02:03.123456789Z"), // 8 bytes
      Instant.parse("1969-12-31T23:59:59.999999999Z"), // 12 bytes
      Instant.parse("1700-01-01T00:00:00.5Z")
    )
    val b = block { pk =>
      times.foreach(pk.packTimestamp(_))
      pk.packNil
    }
    MPC1Decoder.columnType(b) shouldBe MPC1ColumnType.TIMESTAMP
    val nanos = MPC1Decoder.decodeTimestamps("t", b)
    nanos.values(1) shouldBe 1797987723123456789L
    nanos.values(2) shouldBe -1L
    times.indices.map(nanos.getValue(_)) shouldBe times
    nanos.isNull(4) shouldBe true
    val micros = MPC1Decoder.decodeTimestamps("t", b, TimeUnit.MICROS)
    micros.values(1) shouldBe 1797987723123456L
    // Rounded down, not toward the epoch
    micros.values(2) shouldBe -1L
    MPC1Decoder.decodeTimestamps("t", b, TimeUnit.MILLIS).values(3) shouldBe times(3).toEpochMilli
  }

  test("timestamps out of range, and values of other types, are null") {
    val far = Instant.parse("9999-12-31T23:59:59Z")
    val b   = block(
      _.packTimestamp(far)
        .packLong(1)
        .packExtensionTypeHeader(5, 4)
        .writePayload(new Array[Byte](4))
        .packTimestamp(Instant.EPOCH)
    )
    MPC1Decoder.columnType(b) shouldBe MPC1ColumnType.ANY
    val nanos = MPC1Decoder.decodeTimestamps("t", b)
    (0 until 4).map(nanos.isNull(_)) shouldBe Seq(true, true, true, false)
    MPC1Decoder.decodeTimestamps("t", b, TimeUnit.MICROS).getValue(0) shouldBe far
    MPC1Decoder.columnType(
      block(_.packExtensionTypeHeader(5, 1).writePayload(new Array[Byte](1)))
    ) shouldBe MPC1ColumnType.ANY
    // One odd value doesn't fail the column: a timestamp of 5 bytes, and seconds past Instant's range
    val odd = block(
      _.packExtensionTypeHeader(-1, 5)
        .writePayload(new Array[Byte](5))
        .packExtensionTypeHeader(-1, 12)
        .writePayload(Array.fill[Byte](4)(0) ++ (0x7f.toByte +: Array.fill[Byte](7)(-1)))
        .packTimestamp(Instant.EPOCH)
    )
    MPC1Decoder.columnType(odd) shouldBe MPC1ColumnType.ANY
    for unit <- TimeUnit.values do
      val c = MPC1Decoder.decodeTimestamps("t", odd, unit)
      (0 until 3).map(c.isNull(_)) shouldBe Seq(true, true, false)
    // A truncated block does
    intercept[MPC1Exception] {
      MPC1Decoder.decodeTimestamps("t", block(_.packTimestamp(Instant.EPOCH)).dropRight(1))
    }
  }

  test("decode nullable typed columns") {
    val longs = MPC1Decoder.decodeLongs("a", block(_.packLong(-1).packNil.packLong(1L << 40)))
    longs.values.toSeq shouldBe Seq(-1L, 0L, 1L << 40)
    longs.nullFlags.toSeq shouldBe Seq(false, true, false)

    val doubles = MPC1Decoder.decodeDoubles("a", block(_.packDouble(1.5).packLong(2).packNil))
    doubles.values.toSeq shouldBe Seq(1.5, 2.0, 0.0)
    doubles.nullFlags.toSeq shouldBe Seq(false, false, true)

    val bools = MPC1Decoder.decodeBooleans(
      "a",
      block(_.packBoolean(true).packNil.packBoolean(false))
    )
    bools.values.toSeq shouldBe Seq(true, false, false)
    bools.nullFlags.toSeq shouldBe Seq(false, true, false)

    val long = "x" * 300
    val strs = MPC1Decoder.decodeStrings("a", block(_.packString("ab").packNil.packString(long)))
    strs.size shouldBe 3
    strs.getString(0) shouldBe "ab"
    strs.isNull(1) shouldBe true
    strs.getString(2) shouldBe long
    strs.getValue(2) shouldBe long

    val bins = MPC1Decoder.decodeBinaries(
      "a",
      block(_.packBinaryHeader(2).writePayload(Array[Byte](1, 2)).packString("c"))
    )
    bins.getBytes(0).toSeq shouldBe Seq[Byte](1, 2)
    bins.getBytes(1).toSeq shouldBe "c".getBytes("UTF-8").toSeq
    bins.nullFlags shouldBe null
  }

  test("no null flags without nils, and all nulls for a nil-only column") {
    val many = MPC1Decoder.decodeLongs(
      "a",
      block(pk => (0 until 5000).foreach(i => pk.packLong(i)))
    )
    many.size shouldBe 5000
    many.values(4999) shouldBe 4999L
    many.nullFlags shouldBe null

    val nils = MPC1Decoder.decodeStrings("a", block(pk => (0 until 3000).foreach(_ => pk.packNil)))
    nils.size shouldBe 3000
    (0 until 3000).forall(nils.isNull) shouldBe true
  }

  test("read values of another type as nulls") {
    val longs = MPC1Decoder.decodeLongs(
      "a",
      block(
        _.packLong(1).packString("x").packDouble(1.5).packArrayHeader(1).packLong(2).packLong(3)
      )
    )
    longs.values.toSeq shouldBe Seq(1L, 0L, 0L, 0L, 3L)
    longs.nullFlags.toSeq shouldBe Seq(false, true, true, true, false)

    val strs = MPC1Decoder.decodeStrings(
      "a",
      block(_.packBinaryHeader(1).writePayload(Array[Byte](1)).packString("b"))
    )
    strs.isNull(0) shouldBe true
    strs.getString(1) shouldBe "b"

    val bools = MPC1Decoder.decodeBooleans("a", block(_.packLong(1000).packBoolean(true)))
    bools.nullFlags.toSeq shouldBe Seq(true, false)
    bools.values(1) shouldBe true

    val doubles = MPC1Decoder.decodeDoubles("a", block(_.packBoolean(true).packFloat(0.5f)))
    doubles.nullFlags.toSeq shouldBe Seq(true, false)
    doubles.values(1) shouldBe 0.5
  }

  test("an unsigned 64-bit integer over Long.MaxValue") {
    val overflow = Array[Byte](0xcf.toByte) ++ Array.fill[Byte](8)(0xff.toByte)
    MPC1Decoder.decodeLongs("a", overflow).isNull(0) shouldBe true
    MPC1Decoder.decodeDoubles("a", overflow).values(0) shouldBe 18446744073709551615.0

    // 2^63 + 1025 is just over the middle of two doubles, so it rounds up
    val tie = block(_.packBigInteger(java.math.BigInteger("9223372036854776833")))
    MPC1Decoder.decodeDoubles("a", tie).values(0) shouldBe 9223372036854777856.0
  }

  // Every width of integer and string header, both floats, and the other types
  private def packRandom(pk: PureScalaBufferPacker, r: scala.util.Random, kinds: IndexedSeq[Int]) =
    kinds(r.nextInt(kinds.size)) match
      case 0 =>
        pk.packLong(r.nextLong() >> r.nextInt(64))
      case 1 =>
        pk.packDouble(r.nextInt(10000) / 100.0)
      case 2 =>
        pk.packString("s" * Seq(0, 1, 7, 8, 9, 31, 32, 255, 256, 65536)(r.nextInt(10)))
      case 3 =>
        pk.packNil
      case 4 =>
        pk.packFloat(r.nextInt(100) / 4.0f)
      case 5 =>
        // An unsigned 64-bit integer, over Long.MaxValue half of the time
        pk.packBigInteger(java.math.BigInteger(64, r.self))
      case 6 =>
        pk.packBoolean(r.nextBoolean())
      case 7 =>
        val n = r.nextInt(300)
        pk.packBinaryHeader(n).writePayload(Array.fill(n)(1.toByte))
      case 8 =>
        pk.packTimestamp(Instant.ofEpochSecond(r.nextInt(1000000), r.nextInt(1000)))
      case _ =>
        pk.packArrayHeader(2).packLong(1).packString("a")

  test("typed readers agree with the values of random blocks") {
    val columns = Seq(
      IndexedSeq(0),
      IndexedSeq(0, 0, 0, 3),
      IndexedSeq(0, 5),
      IndexedSeq(1),
      IndexedSeq(1, 1, 1, 0, 3, 4),
      IndexedSeq(2),
      IndexedSeq(2, 2, 7),
      0 to 9
    )
    for
      (kinds, i) <- columns.zipWithIndex
      rows       <- Seq(1, 2, 9, 1500)
    do
      val r      = scala.util.Random(i * 10000 + rows)
      val data   = block(pk => (0 until rows).foreach(_ => packRandom(pk, r, kinds)))
      val cursor = wvlet.uni.msgpack.spi.ReadCursor(wvlet.uni.msgpack.impl.ByteArrayBuffer(data), 0)
      val values =
        IndexedSeq.fill(rows) {
          val v = wvlet.uni.msgpack.spi.OffsetUnpacker.unpackValue(cursor)
          cursor.proceedCursor
          v
        }
      val longs    = MPC1Decoder.decodeLongs("a", data)
      val doubles  = MPC1Decoder.decodeDoubles("a", data)
      val strings  = MPC1Decoder.decodeStrings("a", data)
      val binaries = MPC1Decoder.decodeBinaries("a", data)
      Seq(longs, doubles, strings, binaries).map(_.size) shouldBe Seq.fill(4)(rows)
      val wrong = values
        .indices
        .filterNot { row =>
          def get(v: ColumnVector): Any =
            v.getValue(row) match
              case b: Array[Byte] =>
                b.toSeq
              case x =>
                x
          val expected: Seq[Any] =
            values(row) match
              case LongValue(v) =>
                Seq(v, v.toDouble, null, null)
              case BigIntegerValue(v) =>
                Seq(
                  if v.bitLength < 64 then
                    v.longValue
                  else
                    null
                  ,
                  v.doubleValue,
                  null,
                  null
                )
              case DoubleValue(v) =>
                Seq(null, v, null, null)
              case StringValue(v) =>
                Seq(null, null, v, v.getBytes("UTF-8").toSeq)
              case BinaryValue(v) =>
                Seq(null, null, null, v.toSeq)
              case _ =>
                Seq(null, null, null, null)
          Seq(longs, doubles, strings, binaries).map(get) == expected
        }
      (kinds, rows, wrong) shouldBe (kinds, rows, Nil)
    end for
  }

  test("a wrong expected number of rows changes no value") {
    val r     = scala.util.Random(3)
    val rows  = 3000
    val ints  = block(pk => (0 until rows).foreach(_ => packRandom(pk, r, IndexedSeq(0, 0, 3))))
    val reals = block(pk => (0 until rows).foreach(_ => packRandom(pk, r, IndexedSeq(1, 0, 3))))
    val texts = block(pk => (0 until rows).foreach(_ => packRandom(pk, r, IndexedSeq(2, 7, 3))))
    val times = block(pk => (0 until rows).foreach(_ => packRandom(pk, r, IndexedSeq(8, 8, 3))))
    def same(a: ColumnVector, b: ColumnVector): Boolean =
      a.size == b.size &&
        (0 until a.size).forall(i => a.isNull(i) == b.isNull(i)) && (
          (a, b) match
            case (x: ColumnVector.LongColumn, y: ColumnVector.LongColumn) =>
              x.values.sameElements(y.values)
            case (x: ColumnVector.DoubleColumn, y: ColumnVector.DoubleColumn) =>
              x.values.sameElements(y.values)
            case (x: ColumnVector.BinaryColumn, y: ColumnVector.BinaryColumn) =>
              x.offsets.sameElements(y.offsets) && x.data.sameElements(y.data)
            case _ =>
              false
        )
    Seq(1, rows - 1, rows, rows + 1, rows * 100, Int.MaxValue).foreach { expected =>
      val results = Seq(
        same(MPC1Decoder.decodeLongs("a", ints, 0, expected), MPC1Decoder.decodeLongs("a", ints)),
        same(
          MPC1Decoder.decodeDoubles("a", reals, 0, expected),
          MPC1Decoder.decodeDoubles("a", reals)
        ),
        same(
          MPC1Decoder.decodeRaw("a", texts, true, 0, expected),
          MPC1Decoder.decodeBinaries("a", texts)
        ),
        same(
          MPC1Decoder.decodeTimestamps("a", times, TimeUnit.NANOS, 0, expected),
          MPC1Decoder.decodeTimestamps("a", times)
        )
      )
      (expected, results) shouldBe (expected, Seq(true, true, true, true))
    }
    MPC1Decoder.decodeRaw("a", Array.emptyByteArray, true, 0, 10).size shouldBe 0
  }

  test("a block cut inside a value fails, wherever it is cut") {
    val values = Seq[PureScalaBufferPacker => Unit](
      _.packLong(200),
      _.packLong(40000),
      _.packLong(3000000000L),
      _.packLong(1L << 40),
      _.packLong(-1L << 40),
      _.packFloat(0.5f),
      _.packDouble(0.5),
      _.packString("abc"),
      _.packString("x" * 40),
      _.packString("x" * 300),
      _.packBinaryHeader(3).writePayload(Array[Byte](1, 2, 3))
    )
    values.foreach { pack =>
      val value  = block(pack)
      val before = block(pk => (0 until 20).foreach(_ => pack(pk)))
      (1 until value.length).foreach { n =>
        val cut = before ++ value.take(n)
        Seq[Array[Byte] => ColumnVector](
          MPC1Decoder.decodeLongs("a", _),
          MPC1Decoder.decodeDoubles("a", _),
          MPC1Decoder.decodeStrings("a", _),
          MPC1Decoder.decodeBinaries("a", _)
        ).foreach { decode =>
          intercept[MPC1Exception] {
            decode(cut)
          }
        }
      }
    }
  }

  test("a string length over the bytes left fails") {
    // str32 of Int.MaxValue bytes, and of a negative length
    Seq(0x7f, 0xff).foreach { b =>
      val data = Array[Byte](0xdb.toByte, b.toByte, -1, -1, -1, 1, 2, 3)
      intercept[MPC1Exception] {
        MPC1Decoder.decodeStrings("a", data)
      }
    }
  }

  test("fail on a corrupt block") {
    intercept[MPC1Exception] {
      MPC1Decoder.decodeLongs("a", Array[Byte](0xc1.toByte))
    }.getMessage shouldContain "Corrupt MPC1 data in column a"
  }

  test("typed reads by column name") {
    val writer    = MPC1.newWriter(MPC1WriteOptions().noCompression())
    writer.addRow("id"    -> LongValue(1), "name" -> StringValue("a"))
    writer.addRow("score" -> DoubleValue(0.5))
    val file      = MPC1.open(writer.toByteArray)
    file.columnType("id") shouldBe MPC1ColumnType.LONG
    file.readLongs("id").getValue(1) shouldBe null
    file.readStrings("name").getString(0) shouldBe "a"
    file.readDoubles("score").getValue(1) shouldBe 0.5
    file.readDoubles("score").field shouldMatch { case p: ParquetField.Primitive =>
      p.columnIndex shouldBe file.columnNames.indexOf("score")
    }
    intercept[IllegalArgumentException] {
      file.readLongs("no_such_column")
    }

    val timed = MPC1.newWriter(MPC1WriteOptions().noCompression())
    timed.addRow("t" -> TimestampValue(Instant.EPOCH))
    val times = MPC1.open(timed.toByteArray)
    times.columnType("t") shouldBe MPC1ColumnType.TIMESTAMP
    times.readTimestamps("t").getValue(0) shouldBe Instant.EPOCH
    times.readTimestamps(0, TimeUnit.MILLIS).values.toSeq shouldBe Seq(0L)

    val id = file.columnNames.indexOf("id")
    file.columnType(id) shouldBe MPC1ColumnType.LONG
    file.readLongs(id).getValue(0) shouldBe 1L
    file.readColumn(id).toSeq shouldBe Seq(LongValue(1), NilValue)
    file.readStrings(file.columnNames.indexOf("name")).getString(0) shouldBe "a"
    file.readDoubles(file.columnNames.indexOf("score")).getValue(1) shouldBe 0.5
    intercept[IndexOutOfBoundsException] {
      file.readLongs(file.columnNames.size)
    }
    intercept[IndexOutOfBoundsException] {
      file.columnType(-1)
    }
  }

  test("encode and decode block sizes") {
    val sizes = Seq(1L, 127L, 128L, 300L, 16384L, 1L << 35, Long.MaxValue)
    val pk    = PureScalaBufferPacker()
    MPC1Format.encodeIndex(sizes, pk)
    MPC1Format.decodeIndex(pk.toByteArray, 0, pk.writtenSize) shouldBe sizes
  }

  test("a zero size ends the block-size list") {
    val bytes = Array[Byte](0x81.toByte, 0x80.toByte, 0x82.toByte)
    MPC1Format.decodeIndex(bytes, 0, bytes.length) shouldBe Seq(1L)
  }

  test("read a file written by the Java writer") {
    val file = MPC1.open(MPC1TestFiles.bytes("lineitem.mpc1"))
    file.compression shouldBe MPC1Compression.GZIP
    file.columnNames shouldContain "time"
    file.columnNames shouldContain "l_orderkey"
    file.countRows() shouldBe 1876L
    val times = file.readColumn("time").toSeq
    times.size shouldBe 1876
    times.distinct shouldBe Seq(LongValue(908636400L))

    val rows = file.readRows().toSeq
    rows.size shouldBe 1876
    // l_dummy holds only nils, which row maps leave out
    file.readColumn("l_dummy").forall(_ == NilValue) shouldBe true
    rows.head.size shouldBe file.columns.size - 1
    rows.head.get(StringValue("time")) shouldBe Some(LongValue(908636400L))
  }

  test("project columns") {
    val file = MPC1.open(MPC1TestFiles.bytes("lineitem.mpc1"))
    val rows = file.readRows(Seq("l_orderkey", "time", "no_such_column")).toSeq
    rows.size shouldBe 1876
    rows.foreach { r =>
      r.entries.keys.map(_.toUnquotedString).toSet shouldBe Set("l_orderkey", "time")
    }
    // The order of file columns, not of the request
    rows.head.entries.keys.map(_.toUnquotedString).toSeq shouldBe
      file.columnNames.filter(Set("l_orderkey", "time"))
  }

  test("rewrite the Java file and read the same rows") {
    if !canWriteGzip then
      pending("gzip writes are not supported in browsers")
    val original = MPC1.open(MPC1TestFiles.bytes("lineitem.mpc1"))
    val writer   = MPC1.newWriter()
    original.readRows().foreach(writer.add)
    val copy = MPC1.open(writer.toByteArray)
    // Rows carry no nil values, so the all-nil l_dummy column is not rewritten
    copy.columnNames.toSet shouldBe original.columnNames.toSet - "l_dummy"
    copy.readRows().toSeq.map(_.entries.toMap) shouldBe
      original.readRows().toSeq.map(_.entries.toMap)
  }

  for compression <- MPC1Compression.values do
    test(s"round trip rows with ${compression.code}") {
      if compression == MPC1Compression.GZIP && !canWriteGzip then
        pending("gzip writes are not supported in browsers")
      val writer = MPC1.newWriter(MPC1WriteOptions().withCompression(compression))
      writer.add(row("a" -> LongValue(1), "b" -> StringValue("x")))
      writer.add(row("b" -> NilValue, "c" -> DoubleValue(1.5)))
      writer.add(row())
      writer.add(row("a" -> ArrayValue(IndexedSeq(LongValue(1), LongValue(2)))))
      writer.rowCount shouldBe 4L

      val file = MPC1.open(writer.toByteArray)
      file.compression shouldBe compression
      file.columnNames.toSet shouldBe Set("a", "b", "c")
      file.countRows() shouldBe 4L
      file.readRows().toSeq.map(_.entries.toMap) shouldBe
        Seq(
          row("a" -> LongValue(1), "b" -> StringValue("x")),
          row("c" -> DoubleValue(1.5)),
          row(),
          row("a" -> ArrayValue(IndexedSeq(LongValue(1), LongValue(2))))
        ).map(_.entries.toMap)
      file.readColumn("b").toSeq shouldBe Seq(StringValue("x"), NilValue, NilValue, NilValue)
    }

  test("write at a gzip level") {
    if !canWriteGzip then
      skip("Browsers can't write gzip")
    val r    = scala.util.Random(1)
    val rows = IndexedSeq.fill(5000)(row("a" -> LongValue(r.nextInt(50) * r.nextInt(50))))
    def write(options: MPC1WriteOptions): Array[Byte] =
      val w = MPC1.newWriter(options)
      rows.foreach(w.add)
      w.toByteArray
    val files = Seq(1, 6, 9).map { level =>
      val file = write(MPC1WriteOptions.default.withCompressionLevel(level))
      MPC1.open(file).readRows().toSeq shouldBe rows
      file
    }
    (files(2).length < files(0).length) shouldBe true
    write(MPC1WriteOptions.default).toSeq shouldBe files(1).toSeq
    write(MPC1WriteOptions.default.withCompressionLevel(1).noCompressionLevel()).toSeq shouldBe
      files(1).toSeq
  }

  test("reject a gzip level that the compression doesn't take") {
    Seq(
      MPC1WriteOptions.default.withCompressionLevel(0),
      MPC1WriteOptions.default.withCompressionLevel(10),
      MPC1WriteOptions.default.noCompression().withCompressionLevel(1)
    ).foreach { options =>
      intercept[IllegalArgumentException] {
        MPC1.newWriter(options)
      }
    }
  }

  test("read a gzip name block in an uncompressed file") {
    if !canWriteGzip then
      pending("gzip writes are not supported in browsers")
    val names = PureScalaBufferPacker()
    names.packString("a")
    val nameBlock = wvlet.uni.io.Gzip.compress(names.toByteArray)
    val column    = PureScalaBufferPacker()
    column.packLong(1).packNil
    val block  = column.toByteArray
    val header = MPC1Format.encodeHeader(
      MPC1Compression.NONE,
      ArrayValue(IndexedSeq.empty),
      Seq(nameBlock.length.toLong, block.length.toLong)
    )
    val file = MPC1.open(header ++ nameBlock ++ block)
    file.columnNames shouldBe Seq("a")
    file.readColumn("a").toSeq shouldBe Seq(LongValue(1), NilValue)
  }

  test("keep the first non-nil value of a repeated column") {
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
    writer.add(
      Seq[(Value, Value)](
        StringValue("a") -> NilValue,
        StringValue("a") -> LongValue(1),
        StringValue("a") -> LongValue(2)
      )
    )
    MPC1.open(writer.toByteArray).readColumn("a").toSeq shouldBe Seq(LongValue(1))
  }

  test("sparse and dense columns across many rows") {
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
    val n      = 1000
    for i <- 0 until n do
      val kv = Seq.newBuilder[(String, Value)]
      kv += "id" -> LongValue(i)
      // Turns dense after a few hundred rows
      if i >= 200 then
        kv += "late" -> LongValue(i)
      // Stays sparse
      if i            % 50 == 0 then
        kv += "rare" -> StringValue(s"r${i}")
      // One column per row: a very wide, sparse table
      kv += s"c${i % 300}" -> LongValue(i)
      writer.addRow(kv.result()*)

    val file = MPC1.open(writer.toByteArray)
    file.columns.size shouldBe 303
    file.countRows() shouldBe n.toLong
    val late = file.readColumn("late").toIndexedSeq
    late.take(200).forall(_ == NilValue) shouldBe true
    late.drop(200) shouldBe (200 until n).map(i => LongValue(i))
    val rare = file.readColumn("rare").toIndexedSeq
    rare
      .zipWithIndex
      .foreach { (v, i) =>
        if i % 50 == 0 then
          v shouldBe StringValue(s"r${i}")
        else
          v shouldBe NilValue
      }
    file
      .readColumn("c7")
      .toIndexedSeq
      .zipWithIndex
      .foreach { (v, i) =>
        if i % 300 == 7 then
          v shouldBe LongValue(i)
        else
          v shouldBe NilValue
      }
  }

  test("write metadata") {
    val meta   = MapValue(Map(StringValue("k") -> StringValue("v")))
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression().withMetadata(meta))
    writer.addRow("a" -> LongValue(1))
    MPC1.open(writer.toByteArray).metadata shouldBe meta
    val noMeta = MPC1.newWriter(MPC1WriteOptions().noCompression())
    MPC1.open(noMeta.toByteArray).metadata shouldBe ArrayValue(IndexedSeq.empty)
  }

  test("a file without columns has no rows") {
    val file = MPC1.open(MPC1.newWriter(MPC1WriteOptions().noCompression()).toByteArray)
    file.columns shouldBe IndexedSeq.empty
    file.countRows() shouldBe 0L
    file.readRows().hasNext shouldBe false
  }

  test("a header larger than the first read") {
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
    val names  = (0 until 500).map(i => s"column_with_a_long_name_${i}")
    writer.addRow(names.map(n => n -> StringValue(n))*)
    val file = MPC1.open(writer.toByteArray)
    file.columnNames.toSet shouldBe names.toSet
    file.readRows().toSeq.head.size shouldBe 500
  }

  test("reject files that are not MPC1") {
    intercept[MPC1Exception] {
      MPC1.open("PAR1 not an mpc1 file".getBytes)
    }
    val bytes = MPC1.newWriter(MPC1WriteOptions().noCompression()).toByteArray
    intercept[MPC1Exception] {
      MPC1.open(bytes.take(6))
    }
  }

  test("reject non-string column names") {
    val writer = MPC1.newWriter()
    intercept[IllegalArgumentException] {
      writer.add(Seq[(Value, Value)](LongValue(1) -> LongValue(1)))
    }
  }

  test("a rejected row stores no values") {
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
    intercept[IllegalArgumentException] {
      writer.add(
        Seq[(Value, Value)](StringValue("a") -> LongValue(1), LongValue(7) -> LongValue(2))
      )
    }
    writer.addRow("a" -> LongValue(9))
    MPC1.open(writer.toByteArray).readColumn("a").toSeq shouldBe Seq(LongValue(9))
  }

  test("reject block sizes over 63 bits") {
    val bytes = Array.fill[Byte](9)(0x7f) :+ 0xff.toByte
    intercept[MPC1Exception] {
      MPC1Format.decodeIndex(bytes, 0, bytes.length)
    }
  }

  test("reject block sizes whose sum wraps around") {
    val header = MPC1Format.encodeHeader(
      MPC1Compression.NONE,
      NilValue,
      Seq(10L, Long.MaxValue - 5, Long.MaxValue - 5)
    )
    intercept[MPC1Exception](MPC1Format.parseHeader(header, header.length + 100L))
      .getMessage shouldContain "overruns the file"
    // A single block larger than the file
    val one = MPC1Format.encodeHeader(MPC1Compression.NONE, NilValue, Seq(1L, 1000L))
    intercept[MPC1Exception](MPC1Format.parseHeader(one, one.length + 100L))
  }

  test("reject a deeply nested header with MPC1Exception") {
    val body  = Array.fill(100_000)(0x91.toByte) :+ 0xc0.toByte
    val bytes =
      MPC1Format.ContainerMagic ++
        Array(
          (body.length >>> 24).toByte,
          (body.length >>> 16).toByte,
          (body.length >>> 8).toByte,
          body.length.toByte
        ) ++ body
    intercept[MPC1Exception](MPC1.open(bytes)).getMessage shouldContain "TOO_DEEP_NESTING"
  }

  test("keep a sparse column whose values exactly fill the packer's buffer") {
    // The column turns dense at 101 values, which take 505 bytes plus 1 for each 5-character one,
    // so 7 of them make 512
    for longer <- Seq(6, 7, 8) do
      val values = (0 until 1000).map { i =>
        if i % 2 == 1 then
          None
        else if i / 2 < longer then
          Some("abcde")
        else
          Some("wxyz")
      }
      val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
      values
        .zipWithIndex
        .foreach { (v, i) =>
          writer.addRow(("id" -> LongValue(i)) +: v.map(s => "s" -> StringValue(s)).toSeq*)
        }
      val column = MPC1.open(writer.toByteArray).readStrings("s")
      column.size shouldBe values.size
      values
        .indices
        .map(i =>
          if column.isNull(i) then
            None
          else
            Some(column.getString(i))
        ) shouldBe values
  }

  test("accept no rows after writing") {
    val writer = MPC1.newWriter(MPC1WriteOptions().noCompression())
    writer.toByteArray
    intercept[IllegalStateException] {
      writer.addRow("a" -> LongValue(1))
    }
  }

end MPC1Test
