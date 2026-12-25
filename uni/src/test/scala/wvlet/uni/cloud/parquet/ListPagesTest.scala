package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.cloud.parquet.codec.Compressors
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.thrift.CompactWriter
import wvlet.uni.io.codec.ByteBuf
import wvlet.uni.cloud.parquet.io.IntBuf
import wvlet.uni.cloud.parquet.encoding.RleEncoder
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import scala.util.Random

/**
  * Reads of a few rows of list columns, by position or by a filter, must give the rows of a full
  * read, whatever pages the lists are cut into, and read only the pages of those rows
  */
class ListPagesTest extends UniTest:
  import ListPagesTest.*

  private val all = ParquetReadOptions.default

  private class CountingSource(bytes: Array[Byte]) extends ByteSource:
    private val underlying                                  = ByteSource.ofBytes(bytes)
    var bytesRead                                           = 0L
    def name: String                                        = "counted"
    def size: Long                                          = underlying.size
    override private[parquet] def readsSmallRanges: Boolean = true
    def read(offset: Long, length: Int): Array[Byte]        =
      bytesRead += length
      underlying.read(offset, length)

  private def withFile[A](bytes: Array[Byte])(body: ParquetFile => A): A =
    val f = Parquet.open(bytes)
    f.pageWindowSize = 64
    try body(f)
    finally f.close()

  /** Compares reads of position sets, of several batch sizes, with the rows of a full read */
  private def checkPositions(bytes: Array[Byte], numRows: Int, seed: Int, context: String): Unit =
    val rnd = Random(seed)
    withFile(bytes) { f =>
      val full = f.readRows(all).toIndexedSeq
      full.size shouldBe numRows
      for
        share   <- Seq(0.0, 0.01, 0.1, 0.5, 1.0)
        batch   <- Seq(None, Some(7))
        checked <- Seq(true, false)
      do
        val ps    = (0L until numRows.toLong).filter(_ => rnd.nextDouble() < share)
        val opts  = all.copy(batchSize = batch).withVerifyChecksums(checked).withRowPositions(ps)
        val found = f.readRows(opts).toIndexedSeq
        if found != ps.map(p => full(p.toInt)) then
          fail(s"${context}: wrong rows for ${ps.size} positions, batch ${batch}")
    }

  test("read lists of every shape written by Uni") {
    val rnd  = Random(1)
    val rows = (0 until 800).map { i =>
      def size             = rnd.nextInt(4) * rnd.nextInt(6)
      def list[A](a: => A) = Seq.fill(size)(a)
      def opt[A](a: => A)  = Option.when(rnd.nextInt(4) != 0)(a)
      ListRow(
        id = i.toLong,
        floats = Seq.fill(24)(rnd.nextFloat()),
        maybe = opt(list(opt(rnd.nextInt(50)))),
        words = list(s"w${rnd.nextInt(40)}"),
        nested = list(list(opt(rnd.nextLong()))),
        flags = list(rnd.nextBoolean()),
        items = list(ListItem(rnd.nextInt(), list(s"${rnd.nextInt(9)}"))),
        counts = (0 until size).map(k => s"k${k}" -> rnd.nextDouble()).toMap
      )
    }
    for
      dictionary <- Seq(true, false)
      codec      <- Seq(
        CompressionCodec.SNAPPY,
        CompressionCodec.UNCOMPRESSED,
        CompressionCodec.ZSTD,
        CompressionCodec.GZIP
      )
    do
      val bytes = Parquet.writeBytes(
        rows,
        ParquetWriteOptions
          .default
          .withCompression(codec)
          .withRowGroupSize(100 * 1024)
          .withPageSize(1024)
          .withDictionaryEnabled(dictionary)
      )
      checkPositions(bytes, rows.size, 2, s"${codec}, dictionary ${dictionary}")
      withFile(bytes) { f =>
        for
          filter <- Seq(col("id") === 401L, col("id") < 30L, col("id") >= 20L, col("words").isNull)
          batch  <- Seq(None, Some(33))
        do
          val opts                = all.copy(batchSize = batch).withFilter(filter)
          def read(late: Boolean) =
            f.lateMaterialization = late
            f.readAs[ListRow](opts).toSeq
          (read(true) == read(false)) shouldBe true
      }
    end for
  }

  test("read rows that continue over pages") {
    for
      seed  <- 0 until 30
      v2    <- Seq(false, true)
      codec <- Seq(CompressionCodec.SNAPPY, CompressionCodec.UNCOMPRESSED, CompressionCodec.ZSTD)
    do
      val rnd  = Random(seed)
      val rows =
        Seq.fill(120)(
          // Now and then a row longer than several pages
          Seq.fill(rnd.nextInt(4))(
            Seq.fill(
              if rnd.nextInt(15) == 0 then
                90
              else
                rnd.nextInt(4)
            )(Option.when(seed % 3 == 0 || rnd.nextInt(5) != 0)(rnd.nextLong()))
          )
        )
      val bytes = paged(rows, codec, v2, () => 1 + rnd.nextInt(40))
      Parquet.open(bytes).readAs[NestedLongs]().map(_.xs).toSeq shouldBe rows
      checkPositions(bytes, rows.size, seed, s"seed ${seed}, ${codec}, v2 ${v2}")
  }

  test("reject a chunk that starts inside a row, or whose rows don't add up") {
    val rows                                = Seq.fill(20)(Seq(Seq.fill(5)(Some(1L))))
    def read(bytes: Array[Byte], ps: Long*) = intercept[ParquetException](
      withFile(bytes)(_.readRows(all.withRowPositions(ps)).size)
    )
    def pages(numRows: Int, skipLevels: Int = 0) = paged(
      rows,
      CompressionCodec.SNAPPY,
      false,
      () => 7,
      numRows = numRows,
      skipLevels = skipLevels
    )
    read(pages(20, skipLevels = 1), 0L).getMessage shouldContain "middle of a row"
    read(pages(20, skipLevels = 1), 15L).getMessage shouldContain "middle of a row"
    read(pages(21), 0L).getMessage shouldContain "ends after"
    read(pages(19), 0L).getMessage shouldContain "more values"
  }

  test("read only the pages of the selected rows") {
    val rnd  = Random(3)
    val rows = (0 until 2500).map(i => Embedding(i.toLong, Seq.fill(256)(rnd.nextFloat())))
    // 2.5 MB of vectors in one row group of about 40 pages
    val bytes = Parquet.writeBytes(rows, ParquetWriteOptions.default.withPageSize(64 * 1024))
    def bytesFor(opts: ParquetReadOptions, expected: Seq[Embedding]): Long =
      val src = CountingSource(bytes)
      val f   = Parquet.open(src)
      try
        val before = src.bytesRead
        (f.readAs[Embedding](opts).toSeq == expected) shouldBe true
        src.bytesRead - before
      finally
        f.close()
    val full = bytesFor(all, rows)
    val few  = Seq(10, 2100).map(rows(_))
    (bytesFor(all.withRowPositions(Seq(10L, 2100L)), few) < full / 4) shouldBe true
    (bytesFor(all.withFilter(col("id").isIn(10L, 2100L)), few) < full / 4) shouldBe true
    // A source without cheap small reads fetches whole chunks
    withFile(bytes)(_.readAs[Embedding](all.withRowPositions(Seq(10L, 2100L))).toSeq) shouldBe few
  }

  test("hold list columns to maxDecodedBytes when rows are selected") {
    // Four rows of 2^20 null elements each, in a few bytes
    val n     = 1 << 20
    val pages =
      Array.fill(4) {
        val reps = HostileInput.rleRun(1, 0) ++ HostileInput.rleRun(n - 1, 1)
        HostileInput.dataPage(
          n,
          Encoding.PLAIN,
          HostileInput.levels(reps) ++ HostileInput.levels(HostileInput.rleRun(n, 1))
        )
      }
    def file(numValues: Long) = HostileInput.withChunk(
      HostileInput.listFile,
      4,
      pages.flatten,
      numValues = Some(numValues)
    )
    val few = all.withRowPositions(Seq(1L, 2L))
    withFile(file(4L * n)) { f =>
      intercept[ParquetException](f.readRowGroup(0, few.withMaxDecodedBytes(20 * 1024 * 1024)))
        .getMessage shouldContain "maxDecodedBytes"
      f.readRowGroup(0, few).numRows shouldBe 2
    }
    // A value count that would overflow the bound: the chunk is decoded page by page instead
    for bad <- Seq(1L << 43, 1L << 61, Long.MaxValue) do
      withFile(file(bad))(_.readRowGroup(0, few).numRows shouldBe 2)
  }

end ListPagesTest

object ListPagesTest:
  case class ListItem(a: Int, b: Seq[String]) derives Weaver
  case class ListRow(
      id: Long,
      floats: Seq[Float],
      maybe: Option[Seq[Option[Int]]],
      words: Seq[String],
      nested: Seq[Seq[Option[Long]]],
      flags: Seq[Boolean],
      items: Seq[ListItem],
      counts: Map[String, Double]
  ) derives Weaver

  case class Embedding(id: Long, v: Seq[Float]) derives Weaver
  case class NestedLongs(xs: Seq[Seq[Option[Long]]]) derives Weaver

  /**
    * A file of `rows` whose pages end after any number of entries, given by `entries`, so rows
    * continue over pages. The writer ends pages only between rows.
    */
  def paged(
      rows: Seq[Seq[Seq[Option[Long]]]],
      codec: CompressionCodec,
      v2: Boolean,
      entries: () => Int,
      numRows: Int = -1,
      skipLevels: Int = 0
  ): Array[Byte] =
    // Repetition level, definition level, and value of each entry
    val shredded = rows
      .flatMap { row =>
        if row.isEmpty then
          Seq((0, 0, 0L))
        else
          row
            .zipWithIndex
            .flatMap { (inner, i) =>
              val first = math.min(i, 1)
              if inner.isEmpty then
                Seq((first, 1, 0L))
              else
                inner
                  .zipWithIndex
                  .map { (v, k) =>
                    val rep =
                      if k == 0 then
                        first
                      else
                        2
                    (
                      rep,
                      if v.isDefined then
                        3
                      else
                        2
                      ,
                      v.getOrElse(0L)
                    )
                  }
            }
      }
      .drop(skipLevels)
    def encode(levels: Seq[Int]): Array[Byte] =
      val in = IntBuf()
      levels.foreach(in.add)
      val out = ByteBuf(64)
      RleEncoder.encode(in, 2, out)
      out.array.take(out.size)
    val chunk = Array.newBuilder[Byte]
    var left  = shredded
    while left.nonEmpty do
      val (page, rest) = left.splitAt(entries())
      left = rest
      val reps   = encode(page.map(_._1))
      val defs   = encode(page.map(_._2))
      val values =
        page.filter(_._2 == 3).flatMap(e => (0 until 8).map(i => (e._3 >>> (8 * i)).toByte)).toArray
      def compress(b: Array[Byte]) = Compressors.compress(codec, b, b.length, None)
      if v2 then
        val body =
          reps ++ defs ++ (
            if values.isEmpty then
              values
            else
              compress(values)
          )
        val w = CompactWriter()
        w.struct {
          w.i32(1, PageType.DATA_PAGE_V2.id)
          w.i32(2, reps.length + defs.length + values.length)
          w.i32(3, body.length)
          w.structField(8) {
            w.i32(1, page.size)
            w.i32(2, page.count(_._2 != 3))
            w.i32(3, page.count(_._1 == 0))
            w.i32(4, Encoding.PLAIN.id)
            w.i32(5, defs.length)
            w.i32(6, reps.length)
          }
        }
        chunk ++= w.toByteArray
        chunk ++= body
      else
        val raw  = HostileInput.levels(reps) ++ HostileInput.levels(defs) ++ values
        val body = compress(raw)
        chunk ++=
          MetadataEncoder.pageHeader(
            PageHeader(
              PageType.DATA_PAGE,
              raw.length,
              body.length,
              None,
              Some(DataPageHeader(page.size, Encoding.PLAIN, Encoding.RLE, Encoding.RLE)),
              None,
              None
            )
          )
        chunk ++= body
      end if
    end while
    val template = Parquet.writeBytes(
      Seq(NestedLongs(Seq(Seq(Some(1L))))),
      ParquetWriteOptions.default.noDictionary()
    )
    HostileInput.withChunk(
      template,
      if numRows < 0 then
        rows.size.toLong
      else
        numRows.toLong
      ,
      chunk.result(),
      numValues = Some(shredded.size.toLong),
      codec = codec
    )

  end paged

end ListPagesTest
