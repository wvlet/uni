package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import scala.util.Random

case class DfNarrow(id: Long, k: Int, s: Option[String], x: Int, inner: SelInner) derives Weaver
case class DfWide(id: Long, k: Int, s: Option[String], x: Long, inner: SelInner, extra: String)
    derives Weaver

/**
  * A dataset filters rows while it decodes a file where it can. That must return exactly what
  * filtering the decoded batches does, with deleted rows, widened columns, and missing columns.
  */
class DatasetFilterTest extends UniTest:
  FileSystemInit.init()

  private val N = 3000

  private def s(i: Int)     = Option.when(i % 4 != 1)(s"v${i % 37}")
  private def inner(i: Int) = SelInner(
    Option.when(i % 2 == 0)(i % 50),
    Option.when(i % 3 != 0)(s"b${i % 5}")
  )

  private val options = ParquetWriteOptions
    .default
    .withRowGroupSize(32 * 1024)
    .withPageSize(2 * 1024)

  private var root: IOPath = null

  override protected def beforeAll: Unit =
    if !FileSystem.isBrowser then
      root = FileSystem.createTempDirectory("uni-parquet-dataset-filter")
      def put(p: Int, bytes: Array[Byte]): Unit =
        val dir = root.resolve(s"p=${p}")
        FileSystem.createDirectory(dir)
        FileSystem.writeBytes(dir.resolve("data.parquet"), bytes)
      put(
        1,
        Parquet.writeBytes(
          (0 until N).map(i => DfNarrow(i, i * 7919 % 100, s(i), i % 10, inner(i))),
          options
        )
      )
      put(
        2,
        Parquet.writeBytes(
          (0 until N).map(i =>
            DfWide(N + i, i * 31 % 100, s(i), i % 10 + (1L << 40) * (i % 2), inner(i), s"e${i % 3}")
          ),
          options
        )
      )

  override protected def afterAll: Unit =
    if root != null then
      FileSystem.deleteRecursively(root)

  // Runs of rows, single rows, and the first and last row of the file
  private val deleted: Array[Long] = (Seq(0, N - 1) ++ (100 until 180) ++ (0 until N by 13))
    .distinct
    .sorted
    .map(_.toLong)
    .toArray

  private def open(pushDown: Boolean, deletes: Boolean): ParquetDataset =
    if root == null then
      skip("Datasets of local files need a file system")
    val plain = Parquet.dataset(root.path)
    val ds    =
      if deletes then
        ParquetDataset(
          plain.root,
          plain.files,
          plain.partitionColumns,
          None,
          ownsStore = false,
          prefetch = 2,
          rowDeletes = plain.files.map(_.path -> deleted).toMap
        )
      else
        plain
    ds.pushDownFilters = pushDown
    ds

  private def random(rnd: Random, depth: Int): ParquetFilter =
    rnd.nextInt(
      if depth == 0 then
        7
      else
        12
    ) match
      case 0 =>
        col("k") < rnd.nextInt(100)
      case 1 =>
        col("s") === s"v${rnd.nextInt(37)}"
      case 2 =>
        // INT32 in one file and INT64 in the other
        col("x") >= rnd.nextInt(10).toLong
      case 3 =>
        // Only in one file
        col("extra") === s"e${rnd.nextInt(3)}"
      case 4 =>
        col("inner.a") > rnd.nextInt(50)
      case 5 =>
        col("inner.b").isNull
      case 6 =>
        col("p") === (1 + rnd.nextInt(2)).toString
      case 7 =>
        !random(rnd, depth - 1)
      case 8 | 9 | 10 =>
        random(rnd, depth - 1) && random(rnd, depth - 1)
      case _ =>
        random(rnd, depth - 1) || random(rnd, depth - 1)

  test("return the same rows as filtering decoded batches") {
    val rnd     = Random(3)
    val columns = Seq(None, Some(Seq("id")), Some(Seq("extra", "s", "id")), Some(Seq("p")))
    for deletes <- Seq(false, true) do
      val pushed = open(pushDown = true, deletes)
      val plain  = open(pushDown = false, deletes)
      try
        for i <- 0 until 80 do
          val f    = random(rnd, 3)
          val opts =
            columns(i % columns.size).foldLeft(
              ParquetReadOptions
                .default
                .withFilter(f)
                .withBatchSize(
                  if i % 2 == 0 then
                    100
                  else
                    100000
                )
            )((o, cs) => o.withColumns(cs*))
          // A column that no selected file has is an error either way
          def read(ds: ParquetDataset): Either[String, Seq[Map[String, Any]]] =
            try
              Right(ds.readRows(opts).toSeq)
            catch
              case e: IllegalArgumentException =>
                Left(e.getMessage)
          (f, read(pushed)) shouldBe (f, read(plain))
      finally
        pushed.close()
        plain.close()
  }

  test("return the same rows when a filter keeps all or most of them") {
    for
      deletes <- Seq(false, true)
      f <- Seq(col("k") >= 0, col("k") < 50, col("k") >= 0 && col("id") >= 0L && col("s").isNotNull)
    do
      val pushed = open(pushDown = true, deletes)
      val plain  = open(pushDown = false, deletes)
      try
        val opts = ParquetReadOptions.default.withFilter(f)
        val rows = pushed.readRows(opts).toSeq
        rows.isEmpty shouldBe false
        rows shouldBe plain.readRows(opts).toSeq
      finally
        pushed.close()
        plain.close()
  }

  test("drop deleted rows before counting the rows a filter keeps") {
    val ds = open(pushDown = true, deletes = true)
    try
      val live = (0 until N).filterNot(i => deleted.contains(i.toLong))
      val ids  =
        ds.readRows(ParquetReadOptions.default.withFilter(col("p") === "1" && col("k") < 10))
          .map(_("id"))
          .toSeq
      ids shouldBe live.filter(i => i * 7919 % 100 < 10).map(_.toLong)
    finally
      ds.close()
  }

  test("split filtered batches to keep each column within maxDecodedBytes") {
    if FileSystem.isBrowser then
      skip("Datasets of local files need a file system")
    val dir = FileSystem.createTempDirectory("uni-parquet-dataset-limit")
    try
      val wide = (0 until 4000).map(i => DfWide(i, i % 7, Some(s"${i}-" * 60), i, inner(i), "e"))
      FileSystem.writeBytes(
        dir.resolve("data.parquet"),
        Parquet.writeBytes(
          wide,
          ParquetWriteOptions.default.withPageSize(16 * 1024).withDictionaryEnabled(false)
        )
      )
      val ds   = Parquet.dataset(dir.path)
      val opts = ParquetReadOptions
        .default
        .withFilter(col("k") >= 0)
        .withMaxDecodedBytes(256 * 1024)
      try
        val batches = ds.readBatches(opts).toSeq
        batches.map(_.numRows).sum shouldBe 4000
        // The strings take about 1.3 MB
        (batches.size > 4) shouldBe true
      finally
        ds.close()
    finally
      FileSystem.deleteRecursively(dir)
  }

  test("filter asynchronous reads the same way") {
    val f    = col("k") < 20 && col("x") < 5L && col("inner.a").isNotNull
    val opts = ParquetReadOptions.default.withFilter(f)
    val ds   = open(pushDown = true, deletes = true)
    val want =
      val plain = open(pushDown = false, deletes = true)
      try plain.readRows(opts).toSeq
      finally plain.close()
    want.isEmpty shouldBe false
    for
      all    <- ds.readAllRowsAsync(opts)
      stream <- ds.readRowsAsync(opts).scan(Vector.empty[Map[String, Any]])(_ :+ _).lastOption.toRx
    yield
      ds.close()
      all shouldBe want
      stream shouldBe Some(want)
  }

end DatasetFilterTest
