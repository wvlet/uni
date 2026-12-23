package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.format.SortingColumn
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import java.time.Instant

case class SortEvent(
    id: Long,
    name: Option[String],
    score: Option[Double],
    at: Instant,
    tags: Seq[String]
) derives Weaver

/** Compacting Iceberg tables that have a sort order */
class IcebergCompactionSortTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val start = Instant.parse("2026-11-20T00:00:00Z")

  // Rows in an order unlike any sort order; at spans four days
  private def event(i: Int): SortEvent =
    val id = (i * 7919L) % 3001L
    SortEvent(
      id,
      Option.when(id % 11 != 0)(s"n${id % 50}-é"),
      if id % 13 == 0 then
        Some(Double.NaN)
      else
        Option.when(id % 7 != 0)(((id % 97) - 40).toDouble)
      ,
      start.plusSeconds(id * 113),
      Seq.tabulate((id % 3).toInt)(k => s"t${id}-${k}")
    )

  private val options = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  /** A table of `files` data files with this sort order, given as its JSON fields */
  private def table(
      sortFields: String,
      files: Int = 6,
      rowsPerFile: Int = 100,
      properties: Map[String, String] = Map.empty
  ): String =
    val root = newRoot()
    (0 until files).foreach { f =>
      Parquet.writeDataset(
        root,
        (f * rowsPerFile until (f + 1) * rowsPerFile).map(event),
        if f == 0 then
          options.withTableProperties(properties)
        else
          options.withMode(ParquetWriteMode.Append)
      )
    }
    val path = IOPath.parse(s"${root}/metadata/v${files}.metadata.json")
    val json = String(FileSystem.readBytes(path), StandardCharsets.UTF_8)
    val out  = json
      .replaceFirst("\"default-sort-order-id\":0", "\"default-sort-order-id\":3")
      .replaceFirst(
        "\"sort-orders\":\\[",
        s""""sort-orders":[{"order-id":3,"fields":[${sortFields}]},"""
      )
    out shouldNotBe json
    FileSystem.writeString(path, out)
    root

  private def field(
      id: Int,
      transform: String = "identity",
      direction: String = "asc",
      nulls: String = "nulls-first"
  ) =
    s"""{"transform":"${transform}","source-id":${id},"direction":"${direction}","null-order":"${nulls}"}"""

  /** The rows in the order of the files and their rows */
  private def stored(root: String): Seq[SortEvent] =
    val ds = Parquet.dataset(root)
    try ds.readAs[SortEvent]().toSeq
    finally ds.close()

  private def sortOrderIds(root: String): Seq[Any] = liveFiles(root).map(
    _.getOrElse("sort_order_id", null)
  )

  private def filesOf(root: String): Seq[IOPath] = FileSystem.list(IOPath.parse(s"${root}/data"))

  // NaN isn't equal to itself
  private def texts(rows: Seq[SortEvent]): Seq[String] = rows.map(_.toString)

  test("sort the compacted rows by the table's sort order") {
    val root = table(s"${field(2, direction = "desc", nulls = "nulls-last")},${field(1)}")
    sortOrderIds(root).toSet shouldBe Set(null)
    val before = stored(root)
    val c      = Iceberg.compactTable(root)
    c.removedDataFiles shouldBe 6
    c.addedDataFiles shouldBe 1
    // Strings by their UTF-8 bytes, which is the order of the code units here
    val expected = before.sortWith { (a, b) =>
      (a.name, b.name) match
        case (Some(x), Some(y)) if x != y =>
          x > y
        case (Some(_), None) =>
          true
        case (None, Some(_)) =>
          false
        case _ =>
          a.id < b.id
    }
    texts(stored(root)) shouldBe texts(expected)
    sortOrderIds(root) shouldBe Seq(3)
    val ds   = Parquet.dataset(root)
    val file =
      try Parquet.open(ds.files.head.path)
      finally ds.close()
    try
      file.rowGroups.map(_.sortingColumns).toSet shouldBe
        Set(IndexedSeq(SortingColumn(1, true, false), SortingColumn(0, false, true)))
    finally file.close()
  }

  test("merge sorted runs when the rows exceed the memory budget") {
    val order  = s"${field(3, nulls = "nulls-last")},${field(1, direction = "desc")}"
    val inOne  = table(order, rowsPerFile = 500, properties = v3)
    val inRuns = table(order, rowsPerFile = 500, properties = v3)
    val before = filesOf(inRuns).toSet
    Iceberg.compactTable(inOne)
    val c = Iceberg.compactTable(
      inRuns,
      IcebergCompactionOptions
        .default
        .withMaxSortBytes(2000)
        .withTargetFileSize(4000)
        .withMinFileSize(1024 * 1024)
    )
    c.removedDataFiles shouldBe 6
    (c.addedDataFiles > 1) shouldBe true
    texts(stored(inRuns)) shouldBe texts(stored(inOne))
    // NaN is after every number, and nulls are last here
    val scores = stored(inRuns).map(_.score)
    scores.dropWhile(_.exists(!_.isNaN)).dropWhile(_.exists(_.isNaN)).flatten shouldBe Seq.empty
    sortOrderIds(inRuns).toSet shouldBe Set(3)
    // The runs are deleted
    filesOf(inRuns).toSet.diff(before).size shouldBe c.addedDataFiles
  }

  test("rows sorted in runs keep their lineage") {
    val root   = table(field(1, direction = "desc"), properties = v3)
    val before = IcebergLineage.of(root)
    before.size shouldBe 600
    Iceberg.compactTable(root, IcebergCompactionOptions.default.withMaxSortBytes(2000))
    IcebergLineage.of(root) shouldBe before
  }

  test("sort by transforms of columns") {
    val root = table(
      s"${field(4, "day", "desc")},${field(2, "truncate[2]")},${field(1, "bucket[4]")},${field(1)}"
    )
    Iceberg.compactTable(root)
    val rows                                         = stored(root)
    def key(e: SortEvent): (Long, String, Int, Long) = (
      -Math.floorDiv(e.at.getEpochSecond, 86400L),
      e.name.map(_.take(2)).getOrElse(""),
      IcebergBucket.of(e.id, 4),
      e.id
    )
    rows.map(_.id) shouldBe rows.sortBy(key).map(_.id)
    rows.map(_.id) shouldNotBe rows.map(_.id).sorted
    sortOrderIds(root) shouldBe Seq(3)
    // The rows aren't sorted by a column itself
    val ds   = Parquet.dataset(root)
    val file =
      try Parquet.open(ds.files.head.path)
      finally ds.close()
    try file.rowGroups.flatMap(_.sortingColumns) shouldBe IndexedSeq.empty
    finally file.close()
  }

  test("keep the order of the files read when the order can't be applied or sorting is off") {
    val before = (0 until 600).map(event(_).id)
    // tags is a list; zorder isn't a transform Uni computes
    Seq(
      table(field(5))           -> IcebergCompactionOptions.default,
      table(field(1, "zorder")) -> IcebergCompactionOptions.default,
      table(field(1))           -> IcebergCompactionOptions.default.noSorting()
    ).foreach { (root, opts) =>
      Iceberg.compactTable(root, opts).addedDataFiles shouldBe 1
      stored(root).map(_.id).toSet shouldBe before.toSet
      stored(root).map(_.id) shouldNotBe before.sorted
      sortOrderIds(root) shouldBe Seq(null)
    }
  }

end IcebergCompactionSortTest
