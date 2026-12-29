package wvlet.uni.cloud.parquet

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.cloud.parquet.format.CompressionCodec
import wvlet.uni.cloud.parquet.format.Encoding
import wvlet.uni.json.JSON
import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.time.Instant
import java.util.UUID

enum Color derives Weaver:
  case Red,
    Green,
    Blue

case class Address(city: String, zip: Option[String]) derives Weaver

case class Item(name: String, qty: Int, price: BigDecimal) derives Weaver

case class Order(
    id: Long,
    i32: Int,
    i16: Short,
    i8: Byte,
    f: Float,
    d: Double,
    flag: Boolean,
    name: String,
    note: Option[String],
    ts: Instant,
    uuid: UUID,
    amount: BigDecimal,
    color: Color,
    tags: Seq[String],
    scores: Seq[Option[Int]],
    attrs: Map[String, Int],
    optAttrs: Option[Map[String, Option[String]]],
    address: Address,
    billing: Option[Address],
    items: Seq[Item],
    matrix: Option[Seq[Seq[Long]]]
) derives Weaver

object Order:
  private val base = Instant.parse("2026-01-01T00:00:00Z")

  def sample(i: Int): Order = Order(
    id = i.toLong,
    i32 = i * 3 - 100,
    i16 = (i % 300).toShort,
    i8 = (i  % 100 - 50).toByte,
    f = i / 4.0f,
    d = i * 0.5,
    flag = i % 3 == 0,
    name = s"name-${i % 17}",
    note =
      if i % 4 == 0 then
        None
      else
        Some(s"note ${i}")
    ,
    // Microsecond precision: TIMESTAMP(MICROS) drops nanoseconds
    ts = base.plusSeconds(i.toLong).plusNanos(i * 1000L),
    uuid = UUID(i.toLong, -i.toLong),
    amount = BigDecimal(i) * BigDecimal("1.25") - BigDecimal(50),
    color = Color.fromOrdinal(i % 3),
    tags = (0 until i   % 4).map(x => s"t${x}"),
    scores = (0 until i % 3).map(x =>
      if x == 1 then
        None
      else
        Some(x * i)
    ),
    attrs = (0 until i % 3).map(x => s"k${x}" -> x).toMap,
    optAttrs =
      if i % 5 == 0 then
        None
      else
        Some(Map("a" -> Some(s"v${i}"), "b" -> None))
    ,
    address = Address(s"city${i % 5}", Option.when(i % 2 == 0)(s"${10000 + i}")),
    billing = Option.when(i % 3 != 0)(Address("billing", None)),
    items = (0 until i % 3).map(x => Item(s"item${x}", x + 1, BigDecimal(x) + BigDecimal("0.5"))),
    matrix =
      if i % 6 == 0 then
        None
      else
        Some(Seq(Seq(i.toLong, i + 1L), Seq.empty, Seq(-1L)))
  )

end Order

case class Blob(id: Int, data: Array[Byte], opt: Option[Array[Byte]]) derives Weaver

case class Price(id: Int, price: BigDecimal, small: BigDecimal) derives Weaver

case class Simple(id: Long, name: Option[String]) derives Weaver

case class Cardinality(
    id: Long,
    small: Int,
    price: Double,
    rate: Float,
    name: Option[String],
    flag: String,
    pair: Seq[Long]
) derives Weaver

case class Drawn(price: Int, profit: Int, item: Long, name: Option[String], row: Int) derives Weaver

case class Priced(price: Int, row: Int) derives Weaver

case class OptPriced(price: Option[Int]) derives Weaver

case class Tagged(id: Int, tags: Seq[String], note: Option[String]) derives Weaver

case class Recursive(id: Int, children: Seq[Recursive]) derives Weaver

class WriterTest extends UniTest:
  FileSystemInit.init()

  private val orders = (0 until 300).map(Order.sample)

  private def roundTrip[A: Weaver](
      bytes: Array[Byte],
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Seq[A] =
    val f = Parquet.open(bytes)
    try f.readAs[A](options).toSeq
    finally f.close()

  test("derive a schema from a case class") {
    val schema = ParquetSchema.of[Simple]
    schema.toString shouldBe """message schema {
        |  required int64 id
        |  optional byte_array name (String)
        |}""".stripMargin
  }

  test("derive nested lists, maps, and groups") {
    val schema = ParquetSchema.of[Order]
    val s      = schema.toString
    s shouldContain "required group tags (List) {"
    s shouldContain "repeated group list {"
    s shouldContain "required byte_array element (String)"
    s shouldContain "optional int32 element"
    s shouldContain "required group attrs (Map) {"
    s shouldContain "repeated group key_value {"
    s shouldContain "required byte_array key (String)"
    s shouldContain "optional group billing {"
    s shouldContain "required int64 ts (Timestamp(true,MICROS))"
    s shouldContain "required fixed_len_byte_array(16) uuid (Uuid)"
    s shouldContain "required fixed_len_byte_array(16) amount (Decimal(18,38))"
    s shouldContain "required int32 i16 (Integer(16,true))"
  }

  test("reject recursive types") {
    intercept[ParquetException] {
      ParquetSchema.of[Recursive]
    }
  }

  test("write and read back every type") {
    val bytes = Parquet.writeBytes(orders)
    roundTrip[Order](bytes) shouldBe orders
  }

  for codec <- Seq(
      CompressionCodec.UNCOMPRESSED,
      CompressionCodec.SNAPPY,
      CompressionCodec.LZ4_RAW,
      CompressionCodec.ZSTD,
      CompressionCodec.GZIP
    )
  do
    test(s"write with ${codec}") {
      if codec == CompressionCodec.GZIP && FileSystem.isBrowser then
        skip("GZIP needs the platform zlib")
      val opts  = ParquetWriteOptions.default.withCompression(codec)
      val bytes = Parquet.writeBytes(orders, opts)
      val f     = Parquet.open(bytes)
      f.rowGroups.head.columns.head.codec shouldBe codec
      f.close()
      roundTrip[Order](bytes) shouldBe orders
    }

  test("write ZSTD at a compression level") {
    for level <- Seq(1, 9, 19) do
      val bytes = Parquet.writeBytes(
        orders,
        ParquetWriteOptions.default.withCompression(CompressionCodec.ZSTD, level)
      )
      roundTrip[Order](bytes) shouldBe orders
  }

  test("write GZIP at a compression level") {
    if FileSystem.isBrowser then
      skip("Browsers can't write gzip")
    def write(options: ParquetWriteOptions): Array[Byte] = Parquet.writeBytes(orders, options)
    val gzip = ParquetWriteOptions.default.withCompression(CompressionCodec.GZIP)
    for level <- Seq(1, 6, 9) do
      roundTrip[Order](write(gzip.withCompressionLevel(level))) shouldBe orders
    write(gzip.withCompressionLevel(6)).toSeq shouldBe write(gzip).toSeq
    intercept[IllegalArgumentException] {
      write(gzip.withCompressionLevel(10))
    }
  }

  test("reject compression levels the codec does not take") {
    intercept[ParquetException] {
      Parquet.writeBytes(
        Seq(Simple(1, None)),
        ParquetWriteOptions.default.withCompressionLevel(3) // SNAPPY has no levels
      )
    }
    intercept[IllegalArgumentException] {
      Parquet.writeBytes(
        Seq(Simple(1, None)),
        ParquetWriteOptions.default.withCompression(CompressionCodec.ZSTD, 23)
      )
    }
  }

  test("close a row group at 16 MiB by default, or at the size that is set") {
    // 20 rows of 1 MiB, uncompressed since the size counts closed pages as stored
    val rows = (0 until 20).map(i => Simple(i, Some(('a' + i).toChar.toString * (1024 * 1024))))
    def rowsPerGroup(options: ParquetWriteOptions): Seq[Long] =
      val f = Parquet.open(Parquet.writeBytes(rows, options))
      try f.rowGroups.map(_.numRows)
      finally f.close()
    val options = ParquetWriteOptions.default.noDictionary().noCompression()
    rowsPerGroup(options) shouldBe Seq(16L, 4L)
    rowsPerGroup(options.withRowGroupSize(128L * 1024 * 1024)) shouldBe Seq(20L)
  }

  test("close a row group at a number of rows, or at the size when that comes first") {
    def rowsPerGroup(rows: Seq[Simple], options: ParquetWriteOptions): Seq[Long] =
      val f = Parquet.open(Parquet.writeBytes(rows, options))
      try
        f.readAs[Simple]().toSeq shouldBe rows
        f.rowGroups.map(_.numRows)
      finally
        f.close()
    val options = ParquetWriteOptions.default.noDictionary().noCompression()
    val narrow  = (0 until 2500).map(i => Simple(i, None))
    rowsPerGroup(narrow, options.withRowGroupRows(1000)) shouldBe Seq(1000L, 1000L, 500L)
    rowsPerGroup(narrow, options.withRowGroupRows(1250)) shouldBe Seq(1250L, 1250L)
    rowsPerGroup(narrow, options.withRowGroupRows(2501)) shouldBe Seq(2500L)
    rowsPerGroup(narrow, options.withRowGroupRows(1000).noRowGroupRows()) shouldBe Seq(2500L)
    // 10 rows of 1 KiB, in groups of 4 KiB
    val wide  = (0 until 10).map(i => Simple(i, Some(('a' + i).toChar.toString * 1024)))
    val sized = options.withRowGroupSize(4 * 1024)
    rowsPerGroup(wide, sized) shouldBe Seq(4L, 4L, 2L)
    rowsPerGroup(wide, sized.withRowGroupRows(100)) shouldBe Seq(4L, 4L, 2L)
    rowsPerGroup(wide, sized.withRowGroupRows(3)) shouldBe Seq(3L, 3L, 3L, 1L)
    intercept[IllegalArgumentException](options.withRowGroupRows(0))
  }

  test("write more row groups than a row group ordinal can count") {
    def ordinals(groups: Int): Seq[Option[Int]] =
      val rows  = (0 until groups).map(i => Simple(i, None))
      val bytes = Parquet.writeBytes(rows, ParquetWriteOptions.default.withRowGroupRows(1))
      val f     = Parquet.open(bytes)
      try f.rowGroups.map(_.ordinal)
      finally f.close()
    val max = Short.MaxValue + 1
    ordinals(max) shouldBe (0 until max).map(Some(_))
    ordinals(max + 1) shouldBe Seq.fill(max + 1)(None)
  }

  test("write without dictionary encoding") {
    val bytes = Parquet.writeBytes(orders, ParquetWriteOptions.default.noDictionary())
    val f     = Parquet.open(bytes)
    f.rowGroups.head.columns.forall(!_.encodings.contains(Encoding.RLE_DICTIONARY)) shouldBe true
    f.close()
    roundTrip[Order](bytes) shouldBe orders
  }

  test("fall back from dictionary to PLAIN when the dictionary grows too large") {
    val rows = (0 until 5000).map(i => Simple(i % 50, Some(s"distinct-value-${i}")))
    // Pages small enough that dictionary-encoded pages close before the dictionary overflows
    val opts  = ParquetWriteOptions.default.withDictionaryPageSize(4096).withPageSize(256)
    val bytes = Parquet.writeBytes(rows, opts)
    val f     = Parquet.open(bytes)
    val cols  = f.rowGroups.head.columns
    // id stays dictionary-encoded; name falls back
    cols(0).encodings shouldContain Encoding.RLE_DICTIONARY
    cols(1).encodings shouldContain Encoding.RLE_DICTIONARY
    cols(1).encodings shouldContain Encoding.PLAIN
    f.close()
    roundTrip[Simple](bytes) shouldBe rows
    // Batches that end inside a page, and a dictionary run followed by PLAIN values
    roundTrip[Simple](bytes, ParquetReadOptions.default.withBatchSize(7)) shouldBe rows
  }

  test("drop a dictionary that doesn't pay off and rewrite its values as PLAIN") {
    val n    = wvlet.uni.cloud.parquet.writer.ColumnWriter.DictCheckValues + 5000
    val rows = (0 until n).map { i =>
      Cardinality(
        id = i.toLong * 7919,
        small = i % 50,
        price = i * 0.25,
        rate = i.toFloat / 3,
        name = Option.when(i % 5 != 0)(s"name-${i}"),
        flag = Seq("A", "N", "R")(i % 3),
        // A repeated column: two distinct values per row
        pair = Seq(i.toLong, -i.toLong)
      )
    }
    val bytes = Parquet.writeBytes(rows, ParquetWriteOptions.default)
    val f     = Parquet.open(bytes)
    try
      val cols = f.rowGroups.head.columns.map(c => c.path.mkString(".") -> c).toMap
      // Distinct values: no dictionary page and no dictionary-encoded page
      Seq("id", "price", "rate", "name", "pair.list.element").foreach { c =>
        cols(c).encodings shouldNotContain Encoding.RLE_DICTIONARY
        cols(c).dictionaryPageOffset shouldBe None
      }
      // Repeated values keep the dictionary
      Seq("small", "flag").foreach { c =>
        cols(c).encodings shouldContain Encoding.RLE_DICTIONARY
      }
      // Statistics cover the values added while the dictionary was in use
      val idStats = cols("id").statistics.get
      java
        .nio
        .ByteBuffer
        .wrap(idStats.min.get)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .getLong shouldBe 0L
      java
        .nio
        .ByteBuffer
        .wrap(idStats.max.get)
        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .getLong shouldBe (n - 1).toLong * 7919
      String(cols("name").statistics.get.min.get, "UTF-8") shouldBe "name-1"
      cols("name").statistics.get.nullCount shouldBe Some((n / 5).toLong)
    finally
      f.close()
    roundTrip[Cardinality](bytes) shouldBe rows
    roundTrip[Cardinality](bytes, ParquetReadOptions.default.withBatchSize(7)) shouldBe rows
  }

  // Values drawn evenly from a set of the given size
  private def drawn(size: Int)(i: Int): Int =
    (scala.util.hashing.MurmurHash3.mix(17, i) & Int.MaxValue) % size

  private case class Chunk(size: Long, numValues: Long, encodings: Seq[Encoding])

  private def chunksOf(rows: Seq[Drawn], options: ParquetWriteOptions): Seq[Map[String, Chunk]] =
    val bytes = Parquet.writeBytes(rows, options)
    roundTrip[Drawn](bytes) shouldBe rows
    val f = Parquet.open(bytes)
    try f
        .rowGroups
        .map(
          _.columns
            .map(c => c.path.head -> Chunk(c.totalCompressedSize, c.numValues, c.encodings.toSeq))
            .toMap
        )
    finally f.close()

  test("keep a dictionary that pays off only over more values than the first check sees") {
    val rows = (0 until 100000).map { i =>
      Drawn(
        price = drawn(20000)(i),
        profit = drawn(130000)(i),
        // PLAIN compresses to less than the dictionary does, though its raw size is larger
        item = drawn(60000)(i).toLong,
        name = Option.when(i % 7 != 0)(s"name-${drawn(20000)(i)}"),
        row = i
      )
    }
    val snappy                   = ParquetWriteOptions.default
    val Seq(chunks)              = chunksOf(rows, snappy): @unchecked
    val Seq(plain)               = chunksOf(rows, snappy.noDictionary()): @unchecked
    def usesDictionary(c: Chunk) = c.encodings.contains(Encoding.RLE_DICTIONARY)
    usesDictionary(chunks("price")) shouldBe true
    usesDictionary(chunks("name")) shouldBe true
    Seq("profit", "item", "row").foreach(c => usesDictionary(chunks(c)) shouldBe false)
    chunks.foreach((name, c) => (c.size <= plain(name).size) shouldBe true)
    (chunks("price").size < plain("price").size * 9 / 10) shouldBe true
  }

  test("a dictionary on trial doesn't move row groups") {
    // Two PLAIN columns of 4 bytes fill a row group with 50,000 rows. `price` is on trial then
    val rows  = (0 until 120000).map(i => Priced(drawn(20000)(i), i))
    val small = ParquetWriteOptions.default.withRowGroupSize(400000)
    def groupsOf(o: ParquetWriteOptions): Seq[(Long, Boolean)] =
      val bytes = Parquet.writeBytes(rows, o)
      roundTrip[Priced](bytes) shouldBe rows
      val f = Parquet.open(bytes)
      try
        f.rowGroups
          .map(g => g.numRows -> g.columns.head.encodings.contains(Encoding.RLE_DICTIONARY))
          .toSeq
      finally f.close()
    val plain = groupsOf(small.noDictionary())
    plain.size shouldBe 3
    groupsOf(small).map(_._1) shouldBe plain.map(_._1)
    groupsOf(small).take(2).map(_._2) shouldBe Seq(true, true)
  }

  test("a dictionary that overflows after it won a page still lets row groups end") {
    // The first page wins with about 17,500 entries. The second has a few new values, so it wins
    // too, and overflows the limit of 21,000 entries
    val options = ParquetWriteOptions
      .default
      .withPageSize(256000)
      .withDictionaryPageSize(84000)
      .withRowGroupSize(1200000)
    val rows = (0 until 300000).map(i =>
      Priced(
        if i < 64000 || i % 4 != 0 then
          drawn(18000)(i)
        else
          i * 7919
        ,
        i
      )
    )
    val bytes = Parquet.writeBytes(rows, options)
    roundTrip[Priced](bytes) shouldBe rows
    val f = Parquet.open(bytes)
    try
      val g = f.rowGroups.head
      g.columns.head.encodings shouldContain Encoding.RLE_DICTIONARY
      (g.numRows < 200000) shouldBe true
    finally
      f.close()
  }

  test("a page of nulls doesn't end a dictionary's trial") {
    val options = ParquetWriteOptions.default.withPageSize(200000)
    // Pages with the values 0 until 80000, then only nulls, then the same values again
    val nulls = 1000000
    val rows  = (0 until 160000 + nulls).map(i =>
      OptPriced(
        if i < 80000 then
          Some(drawn(15000)(i))
        else if i < 80000 + nulls then
          None
        else
          Some(drawn(15000)(i - 80000 - nulls))
      )
    )
    def sizeOf(rows: Seq[OptPriced], o: ParquetWriteOptions): Long =
      val bytes = Parquet.writeBytes(rows, o)
      roundTrip[OptPriced](bytes) shouldBe rows
      val f = Parquet.open(bytes)
      try f.rowGroups.map(_.columns.head.totalCompressedSize).sum
      finally f.close()
    val before     = sizeOf(rows.take(80000), options)
    val both       = sizeOf(rows, options)
    val plainAfter = sizeOf(rows.drop(80000), options.noDictionary())
    (both < before + plainAfter * 8 / 10) shouldBe true
  }

  test("a dictionary that won a page is dropped at a later page that it doesn't pay off for") {
    // Pages of 64,000 PLAIN values: the first has few distinct ones, the others only new ones
    val options                = ParquetWriteOptions.default.withPageSize(256000)
    def priceOf(n: Int): Chunk =
      val rows = (0 until n).map(i =>
        Priced(
          if i < 64000 then
            drawn(20000)(i)
          else
            i * 7919
          ,
          i
        )
      )
      val bytes = Parquet.writeBytes(rows, options)
      roundTrip[Priced](bytes) shouldBe rows
      roundTrip[Priced](bytes, ParquetReadOptions.default.withBatchSize(1000)) shouldBe rows
      val f = Parquet.open(bytes)
      try
        val c = f.rowGroups.head.columns.head
        Chunk(c.totalCompressedSize, c.numValues, c.encodings.toSeq)
      finally
        f.close()
    val first = priceOf(64000)
    val all   = priceOf(160000)
    first.encodings shouldContain Encoding.RLE_DICTIONARY
    all.encodings shouldContain Encoding.RLE_DICTIONARY
    all.numValues shouldBe 160000L
    // The later pages cost what PLAIN values do, and leave no entries in the dictionary
    (all.size <= first.size + 96000 * 4 + 200) shouldBe true
  }

  test("keep the pages written so far when a dictionary is dropped after one") {
    // Small pages, so dictionary-encoded pages are closed before the check
    val n     = wvlet.uni.cloud.parquet.writer.ColumnWriter.DictCheckValues + 5000
    val rows  = (0 until n).map(i => Simple(i.toLong, Some(s"value-${i}")))
    val bytes = Parquet.writeBytes(rows, ParquetWriteOptions.default.withPageSize(4096))
    val f     = Parquet.open(bytes)
    try
      val name = f.rowGroups.head.columns(1)
      name.encodings shouldContain Encoding.RLE_DICTIONARY
      name.encodings shouldContain Encoding.PLAIN
    finally
      f.close()
    roundTrip[Simple](bytes) shouldBe rows
    roundTrip[Simple](bytes, ParquetReadOptions.default.withBatchSize(7)) shouldBe rows
  }

  test("read dictionary strings in nested columns and small batches") {
    val rows = (0 until 2000).map(i =>
      Tagged(i, Seq.tabulate(i % 4)(j => s"tag-${(i + j) % 5}"), Option.when(i % 3 != 0)("x"))
    )
    val bytes = Parquet.writeBytes(rows, ParquetWriteOptions.default.withPageSize(512))
    roundTrip[Tagged](bytes) shouldBe rows
    roundTrip[Tagged](bytes, ParquetReadOptions.default.withBatchSize(13)) shouldBe rows
  }

  test("split row groups and pages") {
    val rows  = (0 until 20000).map(i => Simple(i, Option.when(i % 10 != 0)(s"n${i % 100}")))
    val opts  = ParquetWriteOptions.default.withRowGroupSize(32 * 1024).withPageSize(2048)
    val bytes = Parquet.writeBytes(rows, opts)
    val f     = Parquet.open(bytes)
    (f.numRowGroups > 1) shouldBe true
    f.numRows shouldBe 20000L
    f.rowGroups.map(_.numRows).sum shouldBe 20000L
    f.close()
    roundTrip[Simple](bytes) shouldBe rows
  }

  test("write statistics that RowGroupFilter uses") {
    val rows  = (0 until 20000).map(i => Simple(i, Some(f"n${i}%05d")))
    val opts  = ParquetWriteOptions.default.withRowGroupSize(32 * 1024)
    val bytes = Parquet.writeBytes(rows, opts)
    val f     = Parquet.open(bytes)
    val stats = f.rowGroups.head.columns.head.statistics.get
    stats.nullCount shouldBe Some(0L)
    stats.isLegacyMinMax shouldBe false
    val n      = f.numRowGroups
    val picked = f.selectRowGroups(
      ParquetReadOptions.default.withRowGroupFilter(col("id") >= 19990L)
    )
    picked shouldBe IndexedSeq(n - 1)
    f.selectRowGroups(ParquetReadOptions.default.withRowGroupFilter(col("name") === "n00005"))
      .shouldBe(IndexedSeq(0))
    f.close()
  }

  test("count nulls in statistics") {
    val rows  = (0 until 100).map(i => Simple(i, Option.when(i % 4 != 0)("x")))
    val bytes = Parquet.writeBytes(rows)
    val f     = Parquet.open(bytes)
    f.rowGroups.head.columns(1).statistics.get.nullCount shouldBe Some(25L)
    f.close()
  }

  test("write binary columns") {
    val rows = (0 until 50).map(i =>
      Blob(i, Array.tabulate(i % 7)(_.toByte), Option.when(i % 2 == 0)(Array[Byte](-1, 0, 1)))
    )
    val bytes = Parquet.writeBytes(rows)
    val back  = roundTrip[Blob](bytes)
    back.size shouldBe rows.size
    back
      .zip(rows)
      .foreach { (a, b) =>
        a.id shouldBe b.id
        a.data.toSeq shouldBe b.data.toSeq
        a.opt.map(_.toSeq) shouldBe b.opt.map(_.toSeq)
      }
  }

  test("set the precision and scale of decimals") {
    val rows = Seq(
      Price(1, BigDecimal("12.34"), BigDecimal("1.5")),
      Price(2, BigDecimal("-99999999.99"), BigDecimal("0"))
    )
    val opts  = ParquetWriteOptions.default.withDecimal(10, 2).withDecimal("small", 3, 1)
    val bytes = Parquet.writeBytes(rows, opts)
    val f     = Parquet.open(bytes)
    f.schema.toString shouldContain "required int64 price (Decimal(2,10))"
    f.schema.toString shouldContain "required int32 small (Decimal(1,3))"
    f.close()
    roundTrip[Price](bytes) shouldBe rows
  }

  test("reject decimals that do not fit") {
    val opts = ParquetWriteOptions.default.withDecimal(4, 2)
    val e    = intercept[ParquetException] {
      Parquet.writeBytes(Seq(Price(1, BigDecimal("123.45"), BigDecimal(0))), opts)
    }
    e.getMessage shouldContain "price"
    intercept[ParquetException] {
      Parquet.writeBytes(Seq(Price(1, BigDecimal("1.234"), BigDecimal(0))), opts)
    }
  }

  test("an empty file reads back with no rows") {
    val bytes = Parquet.writeBytes(Seq.empty[Simple])
    val f     = Parquet.open(bytes)
    f.numRows shouldBe 0L
    f.numRowGroups shouldBe 0
    f.close()
  }

  test("an invalid writer creates no file") {
    if FileSystem.isBrowser then
      skip("no local files in browsers")
    val dir  = FileSystem.createTempDirectory("uni-parquet")
    val path = dir / "invalid.parquet"
    try
      intercept[IllegalArgumentException] {
        Parquet.newRecordWriter(path, ParquetSchema.builder().build())
      }
      intercept[ParquetException] {
        Parquet.newWriter[Recursive](path)
      }
      FileSystem.exists(path) shouldBe false
    finally
      FileSystem.delete(dir)
  }

  test("write a local file") {
    if FileSystem.isBrowser then
      skip("no local files in browsers")
    val dir  = FileSystem.createTempDirectory("uni-parquet")
    val path = dir / "orders.parquet"
    try
      Parquet.write(path.toString, orders)
      Parquet.readAs[Order](path.toString) shouldBe orders
      val w = Parquet.newWriter[Simple](path)
      try
        w.write(Simple(1, Some("a")))
        w.write(Simple(2, None))
        w.numRows shouldBe 2L
      finally
        w.close()
      Parquet.readAs[Simple](path.toString) shouldBe Seq(Simple(1, Some("a")), Simple(2, None))
    finally
      FileSystem.delete(path)
      FileSystem.delete(dir)
  }

  // Record writer

  private val recordSchema = ParquetSchema
    .builder("record")
    .required("id", ParquetType.INT64)
    .optional("name", ParquetType.STRING)
    .optional("tags", ParquetType.list(ParquetType.STRING))
    .optional("ts", ParquetType.TIMESTAMP_MILLIS)
    .optional("price", ParquetType.decimal(9, 2))
    .optional("day", ParquetType.DATE)
    .optional("uuid", ParquetType.UUID)
    .optional(
      "attrs",
      ParquetType.map(ParquetType.STRING, ParquetType.INT32, optionalValues = true)
    )
    .optional(
      "addr",
      ParquetType.struct(
        ParquetColumn.required("city", ParquetType.STRING),
        ParquetColumn.optional("zip", ParquetType.STRING)
      )
    )
    .build()

  private def writeRecords(records: Seq[Any]): Array[Byte] =
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, recordSchema)
    try w.writeAll(records)
    finally w.close()
    out.toByteArray

  private def rows(bytes: Array[Byte]): Seq[Map[String, Any]] =
    val f = Parquet.open(bytes)
    try f.readBatches().flatMap(b => (0 until b.numRows).map(b.row)).toSeq
    finally f.close()

  test("write records from maps, JSON, and value sequences") {
    val ts    = Instant.parse("2026-02-03T04:05:06.789Z")
    val bytes = writeRecords(
      Seq(
        Map(
          "id"    -> 1,
          "name"  -> "aina",
          "tags"  -> Seq("a", "b"),
          "ts"    -> ts,
          "price" -> BigDecimal("12.50"),
          "day"   -> java.time.LocalDate.of(2026, 1, 31),
          "uuid"  -> UUID(1L, 2L),
          "attrs" -> Map("x" -> 1, "y" -> None),
          "addr"  -> Address("tokyo", Some("100"))
        ),
        """{"id": 2, "name": "leo", "tags": [], "ts": "2026-02-03T04:05:06.789Z", "price": "1.5", "day": "2026-01-31", "addr": {"city": "kyoto"}}""",
        Seq(3, "aina", null, null, null, null, null, null, null),
        """[4, null, ["z"], 1770091506789, 3, null, "00000000-0000-0001-0000-000000000002", {"k": 7}, null]"""
      )
    )
    val r = rows(bytes)
    r.size shouldBe 4
    r(0)("id") shouldBe 1L
    r(0)("name") shouldBe "aina"
    r(0)("tags") shouldBe Seq("a", "b")
    r(0)("ts") shouldBe ts
    r(0)("price") shouldBe BigDecimal("12.50")
    r(0)("day") shouldBe java.time.LocalDate.of(2026, 1, 31)
    r(0)("uuid") shouldBe UUID(1L, 2L)
    r(0)("attrs") shouldBe Map("x" -> 1, "y" -> null)
    r(0)("addr") shouldBe Map("city" -> "tokyo", "zip" -> "100")
    r(1)("id") shouldBe 2L
    r(1)("tags") shouldBe Seq.empty
    r(1)("ts") shouldBe ts
    r(1)("price") shouldBe BigDecimal("1.50")
    r(1)("addr") shouldBe Map("city" -> "kyoto", "zip" -> null)
    r(2)("id") shouldBe 3L
    r(2)("name") shouldBe "aina"
    r(2)("tags") shouldBe null
    r(3)("tags") shouldBe Seq("z")
    r(3)("ts") shouldBe Instant.ofEpochMilli(1770091506789L)
    r(3)("price") shouldBe BigDecimal("3.00")
    r(3)("uuid") shouldBe UUID(1L, 2L)
    r(3)("attrs") shouldBe Map("k" -> 7)
  }

  test("write strings read in place and converted ones in the same list") {
    // Strings stay in the row's bytes; numbers and booleans are converted to their own bytes
    val long  = "a string longer than the short-copy loop handles"
    val bytes = writeRecords(
      Seq(
        Map("id" -> 1, "tags" -> Seq("a", 12, long, true, "", 3.5)),
        Map("id" -> 2, "name" -> long, "tags" -> Seq(7, "b"))
      )
    )
    val r = rows(bytes)
    r(0)("tags") shouldBe Seq("a", "12", long, "true", "", "3.5")
    r(1)("name") shouldBe long
    r(1)("tags") shouldBe Seq("7", "b")
  }

  test("write parsed JSON as the same values as JSON strings") {
    val records = Seq(
      """{"id": 1, "name": "aina", "tags": ["a", "c"], "ts": "2026-02-03T04:05:06.789Z"}""",
      """{"id": 2, "name": null, "addr": {"city": "kyoto", "zip": "1"}, "score": 1.5}""",
      """[3, "kai", ["x"], null, 2, null]"""
    )
    val schema = ParquetSchema
      .builder()
      .optional("id", ParquetType.INT64)
      .optional("name", ParquetType.STRING)
      .optional("tags", ParquetType.list(ParquetType.STRING))
      .optional("ts", ParquetType.TIMESTAMP_MICROS)
      .optional("score", ParquetType.DOUBLE)
      .optional(
        "addr",
        ParquetType.struct(
          ParquetColumn.required("city", ParquetType.STRING),
          ParquetColumn.optional("zip", ParquetType.STRING)
        )
      )
      .build()
    def write(rs: Seq[Any]): Seq[Map[String, Any]] =
      val out = java.io.ByteArrayOutputStream()
      val w   = Parquet.newRecordWriter(out, schema)
      try w.writeAll(rs)
      finally w.close()
      rows(out.toByteArray)

    val written = write(records.map(JSON.parseAny(_)))
    written.map(_("id")) shouldBe Seq(1L, 2L, 3L)
    written(1)("addr") shouldBe Map("city" -> "kyoto", "zip" -> "1")
    written shouldBe write(records)
    // JSON values in a map or sequence of Scala values
    write(Seq(Map("id" -> JSON.parseAny("4"), "tags" -> Seq(JSON.parseAny("\"b\""))))).map(r =>
      r("id") -> r("tags")
    ) shouldBe Seq(4L -> Seq("b"))
    intercept[ParquetException](write(Seq(JSON.parseAny("1"))))
  }

  test("match record keys loosely") {
    val schema = ParquetSchema.builder().required("userName", ParquetType.STRING).build()
    val out    = java.io.ByteArrayOutputStream()
    val w      = Parquet.newRecordWriter(out, schema)
    w.write(Map("user_name" -> "aina"))
    w.close()
    rows(out.toByteArray) shouldBe Seq(Map("userName" -> "aina"))
  }

  test("match record keys in any order, exact names before loose ones") {
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT64)
      .optional("userName", ParquetType.STRING)
      .optional(
        "addr",
        ParquetType.struct(
          ParquetColumn.required("city", ParquetType.STRING),
          ParquetColumn.optional("zip", ParquetType.STRING)
        )
      )
      .build()
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, schema)
    w.write("""{"addr": {"zip": "1", "city": "kyoto"}, "user_name": "loose", "id": 1}""")
    w.write("""{"id": 2, "user_name": "loose", "userName": "exact", "extra": [1, {"a": 2}]}""")
    // When a key appears twice, the first one counts
    w.write("""{"id": 3, "id": 4}""")
    w.write(Seq(5, "aina", Map("city" -> "tokyo")))
    w.close()
    rows(out.toByteArray) shouldBe
      Seq(
        Map("id" -> 1L, "userName" -> "loose", "addr" -> Map("city" -> "kyoto", "zip" -> "1")),
        Map("id" -> 2L, "userName" -> "exact", "addr" -> null),
        Map("id" -> 3L, "userName" -> null, "addr"    -> null),
        Map("id" -> 5L, "userName" -> "aina", "addr"  -> Map("city" -> "tokyo", "zip" -> null))
      )
  }

  test("write a record given as Scala values as its packed form") {
    val schema = ParquetSchema
      .builder()
      .optional("flag", ParquetType.BOOLEAN)
      .optional("i32", ParquetType.INT32)
      .optional("i64", ParquetType.INT64)
      .optional("f32", ParquetType.FLOAT)
      .optional("f64", ParquetType.DOUBLE)
      .optional("text", ParquetType.STRING)
      .optional("bin", ParquetType.BINARY)
      .optional("ts", ParquetType.TIMESTAMP_MICROS)
      .optional("day", ParquetType.DATE)
      .optional("price", ParquetType.decimal(18, 2))
      .optional("tags", ParquetType.list(ParquetType.STRING))
      .optional("point", ParquetType.struct(ParquetColumn.required("x", ParquetType.DOUBLE)))
      .build()
    val values: Seq[Any] = Seq(
      null,
      None,
      Some(7),
      Some(Some("nested option")),
      true,
      7,
      -7L,
      7.toShort,
      7.toByte,
      Long.MaxValue,
      BigInt(7),
      1.5f,
      0.1f,
      2.0,
      2.5,
      Double.NaN,
      -0.0,
      'c',
      "",
      "12",
      "true",
      "日本語 \ud83d\ude00",
      "unpaired \ud800",
      "2026-01-02",
      "2026-01-02T03:04:05Z",
      BigDecimal("12.34"),
      Instant.parse("1969-12-31T23:59:59.999999Z"),
      Instant.MAX,
      java.time.LocalDate.of(2026, 1, 2),
      Array[Byte](1, 2),
      Seq("a", null, "b"),
      Seq(1, 2),
      Map("x"     -> 1),
      Map("point" -> 1),
      JSON.parseAny("""{"x": 2.5}"""),
      Address("kyoto", None)
    )
    // The bytes of a file with this row, or the error of the row
    def write(record: Any, packed: Boolean): Either[String, Seq[Byte]] =
      val out = java.io.ByteArrayOutputStream()
      val w   = Parquet.newRecordWriter(out, schema)
      try
        w.write(
          if packed then
            val p = MessagePack.newPacker()
            RecordBytes.pack(p, record)
            MessagePack.newUnpacker(p.toByteArray).unpackValue
          else
            record
        )
        w.close()
        Right(out.toByteArray.toSeq)
      catch
        case e: ParquetException =>
          Left(e.getMessage)
    val names  = schema.fields.map(_.name)
    var stored = 0
    names
      .zipWithIndex
      .foreach { (name, c) =>
        values.foreach { v =>
          val inMap = Map(name -> v)
          val inSeq = names
            .indices
            .map(i =>
              if i == c then
                v
              else
                null
            )
          Seq(inMap, inSeq).foreach { record =>
            val direct = write(record, packed = false)
            if direct != write(record, packed = true) then
              fail(s"${name}: ${v} is written differently in ${record}")
            if direct.isRight then
              stored += 1
          }
        }
      }
    (stored > 200) shouldBe true
  }

  test("follow rows whose keys change order, come and go, or match loosely") {
    val schema = ParquetSchema
      .builder()
      .optional("a", ParquetType.INT64)
      .optional("bC", ParquetType.STRING)
      .optional(
        "s",
        ParquetType.struct(
          ParquetColumn.optional("x", ParquetType.INT64),
          ParquetColumn.optional("y", ParquetType.INT64)
        )
      )
      .build()
    val full  = Map("a" -> 1L, "bC" -> "b", "s" -> Map("x" -> 2L, "y" -> 3L))
    val noBC  = full + ("bC" -> null)
    val cases = Seq[(Any, Map[String, Any])](
      """{"s": {"y": 3, "x": 2}, "bC": "b", "a": 1}"""                          -> full,
      """{"s": {"y": 3, "x": 2}, "bC": "b", "a": 1}"""                          -> full,
      """{"s": {"x": 2, "y": 3}, "b_c": "b", "a": 1}"""                         -> full,
      """{"b_c": "loose", "a": 1, "bC": "b", "s": {"y": 3, "x": 2}}"""          -> full,
      """{"b_c": "loose", "a": 1, "bC": null, "s": {"y": 3, "x": 2}}"""         -> noBC,
      """{"b_c": "b", "BC": "second", "a": 1, "a": 9, "s": {"Y": 3, "x": 2}}""" -> full,
      """{"a": 1, "other": {"a": 5}, "s": {"x": 2, "z": [], "y": 3}}"""         -> noBC,
      scala.collection.immutable.ListMap("s" -> Map("y" -> 3, "x" -> 2), "b_c" -> "b", "a" -> 1) ->
        full,
      scala
        .collection
        .immutable
        .ListMap("b_c" -> "loose", "a" -> 1, "s" -> full("s"), "bC" -> "b") -> full,
      scala
        .collection
        .immutable
        .ListMap("b_c" -> "loose", "a" -> 1, "s" -> full("s"), "bC" -> null) -> noBC,
      // A key that isn't a String takes the general path, after values were staged
      scala.collection.immutable.ListMap("a" -> 1, 5 -> 6, Some("s") -> full("s"), 'x' -> 1) ->
        noBC,
      Map("a" -> 1, "s" -> Map("x" -> 2, "y" -> 3), "no column" -> Object()) -> noBC
    )
    // In both orders, so that each row follows different keys
    Seq(cases, cases.reverse).foreach { cs =>
      val out = java.io.ByteArrayOutputStream()
      val w   = Parquet.newRecordWriter(out, schema)
      cs.foreach((record, _) => w.write(record))
      w.close()
      rows(out.toByteArray) shouldBe cs.map(_._2)
    }
  }

  test("fill columns whose names differ only loosely") {
    val schema = ParquetSchema
      .builder()
      .optional("userName", ParquetType.STRING)
      .optional("user_name", ParquetType.STRING)
      .build()
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, schema)
    w.write(Map("user_name" -> "b", "userName" -> "a"))
    w.write("""{"user_name": "b", "userName": "a"}""")
    w.write("""{"USERNAME": "both"}""")
    w.close()
    rows(out.toByteArray).map(r => (r("userName"), r("user_name"))) shouldBe
      Seq(("a", "b"), ("a", "b"), ("both", "both"))
  }

  test("reject a bad row and keep writing") {
    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, recordSchema)
    val e1  = intercept[ParquetException] {
      w.write(Map("name" -> "no id"))
    }
    e1.getMessage shouldContain "id"
    val e2 = intercept[ParquetException] {
      w.write(Map("id" -> 1, "tags" -> Seq("ok"), "price" -> "abc"))
    }
    e2.getMessage shouldContain "price"
    intercept[ParquetException] {
      w.write("""{"id": "#"}""")
    }
    intercept[ParquetException] {
      w.write("{not json")
    }
    // 1e30 is a whole number but beyond Long; it must not saturate to Long.MaxValue
    intercept[ParquetException] {
      w.write("""{"id": 1e30}""")
    }
    intercept[ParquetException] {
      w.write(Seq(1, 2))
    }
    w.write(Map("id" -> 10, "tags" -> Seq("kept")))
    w.numRows shouldBe 1L
    w.close()
    val r = rows(out.toByteArray)
    r.size shouldBe 1
    r.head("id") shouldBe 10L
    r.head("tags") shouldBe Seq("kept")
  }

  test("reject writes after close") {
    val w = Parquet.newRecordWriter(java.io.ByteArrayOutputStream(), recordSchema)
    w.close()
    intercept[ParquetException] {
      w.write(Map("id" -> 1))
    }
  }

  test("an I/O error closes the writer without a footer") {
    var fail = false
    val sink = java.io.ByteArrayOutputStream()
    val out  =
      new java.io.OutputStream:
        override def write(b: Int): Unit                             = write(Array(b.toByte), 0, 1)
        override def write(b: Array[Byte], off: Int, len: Int): Unit =
          if fail then
            throw java.io.IOException("disk full")
          sink.write(b, off, len)
    val w = Parquet.newWriter[Simple](out)
    w.write(Simple(1, None))
    fail = true
    intercept[java.io.IOException] {
      w.close()
    }
    intercept[ParquetException] {
      w.write(Simple(2, None))
    }
    intercept[ParquetException] {
      Parquet.open(sink.toByteArray)
    }
  }

  test("reject GZIP in browsers, and BROTLI everywhere") {
    if FileSystem.isBrowser then
      intercept[ParquetException] {
        Parquet.writeBytes(
          Seq(Simple(1, None)),
          ParquetWriteOptions.default.withCompression(CompressionCodec.GZIP)
        )
      }
    intercept[ParquetException] {
      Parquet.writeBytes(
        Seq(Simple(1, None)),
        ParquetWriteOptions.default.withCompression(CompressionCodec.BROTLI)
      )
    }
  }

end WriterTest
