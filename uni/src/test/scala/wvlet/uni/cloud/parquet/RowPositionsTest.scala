package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.io.ListOptions
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.util.Random

/**
  * A read of rows by position must give exactly the rows picked out of a full read. `SelRow` is
  * [[LateMaterializationTest]]'s, with nulls, a struct, and a list.
  */
class RowPositionsTest extends UniTest:
  FileSystemInit.init()

  private val numRows = 5000
  private val rows    = (0 until numRows).map { i =>
    SelRow(
      id = i.toLong,
      k = (i * 7919) % 1000,
      flag = Option.when(i % 5 != 0)(i % 3 == 0),
      f = Option.when(i % 7 != 0)(i.toFloat / 3),
      d = (i % 97).toDouble,
      s = Option.when(i % 4 != 1)(s"v${i % 37}"),
      word = s"w${i}" * (i % 3 + 1),
      inner =
        Option.when(i % 9 != 0)(
          SelInner(Option.when(i % 2 == 0)(i), Option.when(i % 3 != 0)(s"b${i % 5}"))
        ),
      tags = (0 until i % 3).map(t => s"t${t}")
    )
  }

  /** Several row groups of several pages each, of dictionary and of PLAIN values */
  private val files = Seq(true, false).map(dictionary =>
    Parquet.writeBytes(
      rows,
      ParquetWriteOptions
        .default
        .withRowGroupSize(64 * 1024)
        .withPageSize(2 * 1024)
        .withDictionaryEnabled(dictionary)
    )
  )

  /** Counts the bytes read. With `small` false, each read counts as a request, as over HTTP. */
  private class CountingSource(bytes: Array[Byte], small: Boolean) extends ByteSource:
    private val underlying                                  = ByteSource.ofBytes(bytes)
    var bytesRead                                           = 0L
    def name: String                                        = "counted"
    def size: Long                                          = underlying.size
    override private[parquet] def readsSmallRanges: Boolean = small
    def read(offset: Long, length: Int): Array[Byte]        =
      bytesRead += length
      underlying.read(offset, length)

  private def withFile[A](bytes: Array[Byte], small: Boolean = true, pageWindow: Int = 64)(
      body: ParquetFile => A
  ): A =
    val f = Parquet.open(CountingSource(bytes, small))
    // So that the small chunks here are read page by page
    f.pageWindowSize = pageWindow
    try body(f)
    finally f.close()

  /** The rows of the batches with their values and dictionary entries, as comparable strings */
  private def describe(batches: Iterator[ColumnBatch]): IndexedSeq[String] =
    batches
      .flatMap { b =>
        (0 until b.numRows).map { i =>
          b.columns
            .map { v =>
              val entry =
                v match
                  case c: BinaryColumn =>
                    s"#${c.dictionaryIndex(i)}"
                  case _ =>
                    ""
              s"${v.name}=${ParquetJson.fromRow(Map("v" -> v.getValue(i))).toJSON}${entry}"
            }
            .mkString(",")
        }
      }
      .toIndexedSeq

  /** Shows only the first difference */
  private def same(found: Seq[String], expected: Seq[String], context: String): Unit =
    val i = found.zip(expected).indexWhere(_ != _)
    if i >= 0 then
      s"${context}, row ${i}: ${found(i)}" shouldBe s"${context}, row ${i}: ${expected(i)}"
    s"${context}: ${found.size} rows" shouldBe s"${context}: ${expected.size} rows"

  private val all = ParquetReadOptions.default

  /** Sets of positions of a file with n rows, from none to all */
  private def positionSets(n: Int, seed: Int): Seq[IndexedSeq[Long]] =
    val rnd                       = Random(seed)
    def sample(share: Double)     = (0L until n.toLong).filter(_ => rnd.nextDouble() < share)
    def run(from: Int, size: Int) = (from.toLong until math.min(n, from + size).toLong)
    Seq(
      IndexedSeq.empty,
      run(0, 1),
      run(n - 1, 1),
      IndexedSeq(0L, n - 1L).distinct,
      run(n / 3, 700),
      sample(0.002),
      sample(0.05),
      sample(0.5),
      sample(0.98),
      run(0, n)
    )

  test("give the rows of a full read at the positions") {
    for
      (bytes, i) <- files.zipWithIndex
      small      <- Seq(true, false)
      batchSize  <- Seq(None, Some(333))
    do
      withFile(bytes, small) { f =>
        (f.numRowGroups > 1) shouldBe true
        val opts = all.copy(batchSize = batchSize)
        val full = describe(f.readBatches(all))
        positionSets(numRows, i).foreach { ps =>
          same(
            describe(f.readBatches(opts.withRowPositions(ps))),
            ps.map(p => full(p.toInt)),
            s"file ${i}, small reads ${small}, batch ${batchSize}, ${ps.size} positions"
          )
        }
      }
  }

  test("reject a row group index outside the file") {
    withFile(files.head) { f =>
      for
        index <- Seq(-1, f.numRowGroups, f.numRowGroups + 1)
        opts  <- Seq(all, all.withRowPositions(Seq(0L)))
      do
        intercept[IndexOutOfBoundsException](f.readRowGroup(index, opts)).getMessage shouldContain
          s"Row group ${index} is out of range"
    }
  }

  test("read selected columns, struct fields, and no lists") {
    withFile(files.head) { f =>
      val ps = positionSets(numRows, 7)(5)
      for names <- Seq(Seq("word"), Seq("inner.b", "id"), Seq("tags"), Seq("id", "s", "d")) do
        val opts = all.withColumns(names*)
        val full = describe(f.readBatches(opts))
        same(
          describe(f.readBatches(opts.withRowPositions(ps))),
          ps.map(p => full(p.toInt)),
          names.mkString(",")
        )
      f.readAs[SelRow](all.withRowPositions(ps)).toSeq shouldBe ps.map(p => rows(p.toInt))
      // Only the number of rows is left without columns
      f.readBatches(all.withColumns().withRowPositions(ps)).map(_.numRows).sum shouldBe ps.size
    }
  }

  test("take positions in any order and repeated, and return each row once in file order") {
    withFile(files.head) { f =>
      def ids(positions: Long*) = f.readAs[SelRow](all.withRowPositions(positions)).map(_.id).toSeq
      ids(4000, 3, 3, 1200, 4000, 0) shouldBe Seq(0, 3, 1200, 4000)
      ids() shouldBe Nil
      f.readBatches(all.withRowPositions(Nil)).isEmpty shouldBe true
      f.selectRowGroups(all.withRowPositions(Nil)) shouldBe Nil
      f.readAs[SelRow](all.withRowPositions(Seq(1L)).noRowPositions()).size shouldBe numRows
    }
  }

  test("reject positions outside the file") {
    withFile(files.head) { f =>
      for bad <- Seq(-1L, numRows.toLong, Long.MaxValue, Long.MinValue) do
        val opts = all.withRowPositions(Seq(5L, bad))
        val e    = intercept[IllegalArgumentException](f.readBatches(opts))
        e.getMessage shouldContain s"Row position ${bad} "
        intercept[IllegalArgumentException](f.readRowGroup(0, opts))
    }
  }

  test("reject positions outside the file in an async read") {
    val f = Parquet.open(files.head)
    f.readAllRowsAsync(all.withRowPositions(Seq(-1L)))
      .map(_ => "read")
      .recover { case e: IllegalArgumentException =>
        e.getMessage
      }
      .map { m =>
        f.close()
        m shouldContain "Row position -1"
      }
  }

  test("read a row group's rows by their positions in the file") {
    withFile(files.last) { f =>
      val ps     = positionSets(numRows, 3)(5)
      val starts = f.rowGroups.map(_.numRows).scanLeft(0L)(_ + _)
      val opts   = all.withRowPositions(ps)
      val hit    = (0 until f.numRowGroups).filter { g =>
        val inGroup = ps.filter(p => p >= starts(g) && p < starts(g + 1))
        val batch   = f.readRowGroup(g, opts)
        batch.numRows shouldBe inGroup.size
        batch.columnNames shouldBe f.schema.fields.map(_.name)
        ParquetFile.rows(batch, summon[wvlet.uni.weaver.Weaver[SelRow]], opts).toSeq shouldBe
          inGroup.map(p => rows(p.toInt))
        inGroup.nonEmpty
      }
      f.selectRowGroups(opts) shouldBe hit
    }
  }

  test("combine positions with a filter and deleted rows") {
    val filters = Seq[ParquetFilter](
      col("k") < 500,
      col("s") === "v3" || col("inner.a").isNull,
      col("d") > 10.0 && col("word") > "w3" && col("k") < 900,
      col("id") < 0
    )
    for
      bytes <- files
      small <- Seq(true, false)
    do
      withFile(bytes, small) { f =>
        val starts  = f.rowGroups.map(_.numRows).scanLeft(0L)(_ + _)
        val deleted = (0L until numRows.toLong).filter(_ % 3 == 0).toArray
        for
          filter <- filters
          ps     <- positionSets(numRows, 11)
        do
          // The filter alone, with the row's id to tell its position
          val matching = f.readAs[SelRow](all.withFilter(filter)).map(_.id).toSet
          val opts     = all.withFilter(filter).withRowPositions(ps)
          val kept     = ps.filter(matching)
          f.readAs[SelRow](opts).toSeq shouldBe kept.map(p => rows(p.toInt))
          f.readBatches(opts.withColumns("word")).flatMap(_.rows).map(_("word")).toSeq shouldBe
            kept.map(p => rows(p.toInt).word)
          def live(o: ParquetReadOptions) = (0 until f.numRowGroups)
            .flatMap(f.rowGroupBatches(_, o, deleted))
            .flatMap(ParquetFile.rows(_, summon[wvlet.uni.weaver.Weaver[SelRow]], o))
          live(opts) shouldBe kept.filter(_ % 3 != 0).map(p => rows(p.toInt))
          live(all.withRowPositions(ps)) shouldBe ps.filter(_ % 3 != 0).map(p => rows(p.toInt))
      }
  }

  test("read asynchronously") {
    val f  = Parquet.open(files.head)
    val ps = positionSets(numRows, 5)(6)
    f.readAllAsync[SelRow](all.withRowPositions(ps))
      .map { found =>
        f.close()
        found shouldBe ps.map(p => rows(p.toInt))
      }
  }

  test("read only the pages of the rows from a source with cheap small reads") {
    def bytesFor(small: Boolean, opts: ParquetReadOptions): Long =
      val src = CountingSource(files.last, small)
      val f   = Parquet.open(src)
      f.pageWindowSize = 64
      val before = src.bytesRead
      f.readBatches(opts).foreach(_ => ())
      f.close()
      src.bytesRead - before
    val word = all.withColumns("word")
    val few  = word.withRowPositions(Seq(100L, 4900L))
    val full = bytesFor(true, word)
    (bytesFor(true, few) < full / 3) shouldBe true
    // Without positions, and when a read is a request, whole chunks are fetched as before
    bytesFor(false, word) shouldBe full
    (bytesFor(false, few) > bytesFor(true, few)) shouldBe true
  }

  test("read columns too large to select, in batches cut by their values") {
    val f = Parquet.open(files.last)
    try
      f.batchSoftLimit = 4096
      positionSets(numRows, 13).foreach { ps =>
        f.readAs[SelRow](all.withRowPositions(ps)).toSeq shouldBe ps.map(p => rows(p.toInt))
      }
    finally
      f.close()
  }

  test("give the rows of a full read on the test files") {
    val root  = TestFiles.path("duckdb").parent.get
    val paths = Seq("apache", "duckdb").flatMap(d =>
      FileSystem
        .list(IOPath.parse(s"${root.path}/${d}"), ListOptions(extensions = Seq("parquet")))
        .map(_.path)
    )
    var checked     = 0
    var withIndexes = 0
    paths
      // More than 2 GiB of values in one chunk
      .filterNot(_.endsWith("large_string_map.brotli.parquet"))
      .foreach { path =>
        val bytes = FileSystem.readBytes(IOPath.parse(path))
        val full  =
          try
            withFile(bytes)(f => Some(describe(f.readBatches(all))))
          catch
            // Encrypted, corrupt, or unsupported here
            case e: ParquetException =>
              None
        full
          .filter(_.nonEmpty)
          .foreach { full =>
            for
              small  <- Seq(true, false)
              window <- Seq(1, 4096)
            do
              withFile(bytes, small, window) { f =>
                if f.rowGroups.exists(_.columns.exists(_.offsetIndexOffset.isDefined)) then
                  withIndexes += 1
                positionSets(full.size, checked).foreach { ps =>
                  same(
                    describe(f.readBatches(all.withRowPositions(ps))),
                    ps.map(p => full(p.toInt)),
                    s"${path}, ${ps.size} positions"
                  )
                }
              }
            checked += 1
          }
      }
    (checked > 40) shouldBe true
    (withIndexes > 0) shouldBe true
  }

  test("a dataset refuses positions") {
    if !FileSystem.isBrowser then
      val ds = Parquet.dataset(TestFiles.path("delta/partitioned").path)
      try
        val opts = all.withRowPositions(Seq(0L))
        intercept[IllegalArgumentException](ds.readBatches(opts)).getMessage shouldContain
          "withRowPositions"
      finally
        ds.close()
  }

end RowPositionsTest
