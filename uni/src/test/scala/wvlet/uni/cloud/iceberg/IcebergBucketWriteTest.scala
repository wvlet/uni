package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest

import java.nio.charset.StandardCharsets
import java.time.LocalDate

case class IcebergBucketed(id: Long, id_bucket: Long) derives wvlet.uni.weaver.Weaver

/** Writes Iceberg tables partitioned by `bucket[N]` transforms and reads their buckets back */
class IcebergBucketWriteTest extends UniTest:
  FileSystemInit.init()
  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): String =
    val root = FileSystem.createTempDirectory("uni-iceberg-bucket")
    dirs = root :: dirs
    root.resolve("sales").path

  private val d1 = LocalDate.of(2026, 11, 20)
  private val d2 = LocalDate.of(2026, 11, 21)

  private val sales = (1 to 40).map { i =>
    IcebergSale(
      i.toLong,
      s"item${i % 7}",
      if i % 2 == 0 then
        d1
      else
        d2
      ,
      Option.when(i % 3 != 0)("JP")
    )
  }

  private val byId = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)
    .withBucketBy("id", 4)

  private def spec(root: String, version: Int): Seq[JSONObject] =
    val m = JSON
      .parse(
        String(
          FileSystem.readBytes(IOPath.parse(s"${root}/metadata/v${version}.metadata.json")),
          StandardCharsets.UTF_8
        )
      )
      .asInstanceOf[JSONObject]
    m.get("partition-specs") match
      case Some(JSONArray(specs)) =>
        specs.last.asInstanceOf[JSONObject].get("fields") match
          case Some(JSONArray(fs)) =>
            fs.map(_.asInstanceOf[JSONObject]).toSeq
          case _ =>
            Seq.empty
      case _ =>
        Seq.empty

  // Every file's rows are in the bucket its manifest entry records
  private def checkBuckets(ds: ParquetDataset, column: String, buckets: Int)(
      key: IcebergSale => Any
  ): Unit = ds
    .files
    .foreach { f =>
      val b    = f.buckets(column)
      val rows = ds.withFiles(Seq(f)).readAs[IcebergSale]().toSeq
      rows.nonEmpty shouldBe true
      rows.foreach(r => IcebergBucket.of(key(r), buckets) shouldBe b)
    }

  test("should write one file per bucket and record bucket[N] in the spec") {
    val root = newRoot()
    Parquet.writeDataset(root, sales, byId)
    val fields = spec(root, 1)
    fields.size shouldBe 1
    fields.head.get("transform") shouldBe Some(JSONString("bucket[4]"))
    fields.head.get("name") shouldBe Some(JSONString("id_bucket"))
    val ds = Parquet.dataset(root)
    try
      ds.bucketCounts shouldBe Map("id" -> 4)
      ds.files.size shouldBe 4
      ds.files.map(_.buckets("id")).sorted shouldBe Seq(0, 1, 2, 3)
      ds.readAs[IcebergSale]().toSeq.sortBy(_.id) shouldBe sales
      checkBuckets(ds, "id", 4)(_.id)
    finally
      ds.close()
  }

  test("should bucket within identity partitions and by string columns") {
    val root = newRoot()
    Parquet.writeDataset(
      root,
      sales,
      ParquetDatasetWriteOptions
        .default
        .withTableFormat(ParquetTableFormat.Iceberg)
        .withPartitionBy("dt")
        .withBucketBy("item", 3)
    )
    spec(root, 1).map(_.get("transform")) shouldBe
      Seq(Some(JSONString("identity")), Some(JSONString("bucket[3]")))
    val ds = Parquet.dataset(root)
    try
      ds.bucketCounts shouldBe Map("item" -> 3)
      ds.readAs[IcebergSale]().toSeq.sortBy(_.id) shouldBe sales
      checkBuckets(ds, "item", 3)(_.item)
      ds.files
        .foreach(f =>
          f.partitions("dt") shouldMatch { case _: LocalDate =>
          }
        )
    finally
      ds.close()
  }

  test("should append to a bucketed table with its spec") {
    val root = newRoot()
    Parquet.writeDataset(root, sales.take(20), byId)
    Parquet.writeDataset(root, sales.drop(20), byId.withMode(ParquetWriteMode.Append))
    Parquet.writeDataset(
      root,
      Seq(IcebergSale(41, "x", d1, None)),
      byId.noPartitionTransforms().withMode(ParquetWriteMode.Append)
    )
    val ds = Parquet.dataset(root)
    try
      ds.bucketCounts shouldBe Map("id" -> 4)
      ds.readAs[IcebergSale]().toSeq.map(_.id).sorted shouldBe (1L to 41L)
      checkBuckets(ds, "id", 4)(_.id)
    finally
      ds.close()
    intercept[ParquetException] {
      Parquet.writeDataset(
        root,
        sales,
        byId.noPartitionTransforms().withBucketBy("id", 8).withMode(ParquetWriteMode.Append)
      )
    }.getMessage shouldContain "bucket[4](id)"
  }

  test("should keep bucket counts only when every live spec agrees") {
    val root = newRoot()
    Parquet.writeDataset(root, sales, byId)
    Parquet.writeDataset(
      root,
      sales,
      byId.noPartitionTransforms().withBucketBy("id", 8).withMode(ParquetWriteMode.Overwrite)
    )
    val ds = Parquet.dataset(root)
    try
      ds.bucketCounts shouldBe Map("id" -> 8)
      checkBuckets(ds, "id", 8)(_.id)
    finally
      ds.close()
  }

  test("should update rows of a bucketed table into their new buckets") {
    val root = newRoot()
    Parquet.writeDataset(root, sales, byId)
    Iceberg.updateRows[IcebergSale](root, ParquetFilter.col("id") === 5L)(_.copy(id = 105)) shouldBe
      1L
    val ds = Parquet.dataset(root)
    try
      ds.readAs[IcebergSale]().toSeq.map(_.id).sorted shouldBe
        ((1L to 40L).filterNot(_ == 5L) :+ 105L)
      ds.files
        .foreach { f =>
          ds.withFiles(Seq(f))
            .readAs[IcebergSale]()
            .foreach(r => IcebergBucket.of(r.id, 4) shouldBe f.buckets("id"))
        }
    finally
      ds.close()
  }

  test("should reject two partition fields of one column and clashing field names") {
    intercept[ParquetException] {
      Parquet.writeDataset(newRoot(), sales, byId.withPartitionBy("id"))
    }.getMessage shouldContain "twice"
    intercept[ParquetException] {
      Parquet.writeDataset(
        newRoot(),
        Seq(IcebergBucketed(1, 2)),
        ParquetDatasetWriteOptions
          .default
          .withTableFormat(ParquetTableFormat.Iceberg)
          .withBucketBy("id", 4)
      )
    }.getMessage shouldContain "id_bucket"
  }

  test("should report written files' buckets under the bucket field name") {
    val files = Parquet.writeDataset(newRoot(), sales, byId)
    files.foreach { f =>
      f.partitions.keySet shouldBe Set("id_bucket")
    }
  }

  test("should reject bucket partitions outside Iceberg tables") {
    intercept[ParquetException] {
      Parquet.writeDataset(
        newRoot(),
        sales,
        ParquetDatasetWriteOptions.default.withBucketBy("id", 4)
      )
    }.getMessage shouldContain "withBucketBy"
  }

end IcebergBucketWriteTest
