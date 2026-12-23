package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

/** Damaged pages that still decode must not be copied into files with valid CRCs */
class IcebergChecksumTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val unverified = IcebergCompactionOptions.default.withVerifyChecksums(false)

  private def dataFiles(root: String): Seq[IOPath] =
    val ds = Parquet.dataset(root)
    try ds.files.map(f => IOPath.parse(f.path))
    finally ds.close()

  private def storedFiles(root: String): Set[String] =
    ParquetDataset.listLocal(IOPath.parse(root)).map(_.path).toSet

  /** Gives the pages of a column a CRC that doesn't match them */
  private def damage(file: IOPath, column: String): Unit = FileSystem.writeBytes(
    file,
    PageChecksumTest.damaged(FileSystem.readBytes(file))(_.column == column)
  )

  private def failsWithoutCommit(root: String)(body: => Any): Unit =
    val before = newestVersion(root)
    val files  = storedFiles(root)
    intercept[ParquetException](body).getMessage shouldContain "CRC"
    newestVersion(root) shouldBe before
    storedFiles(root) shouldBe files

  test("a compaction of a damaged data file commits nothing") {
    val root = create()
    Iceberg.deleteRows(root, col("id") === 2L || col("id") === 4L) shouldBe 2L
    val expected = ids(root)
    dataFiles(root).foreach(damage(_, "item"))
    // The damage doesn't stop a plain read
    ids(root) shouldBe expected
    failsWithoutCommit(root)(Iceberg.compactTable(root))
    Iceberg.compactTable(root, unverified).rows shouldBe 3L
    ids(root) shouldBe expected
  }

  test("a damaged file after an intact one leaves no new files") {
    val root = create()
    Iceberg.deleteRows(root, col("id") === 2L || col("id") === 4L) shouldBe 2L
    damage(dataFiles(root).last, "item")
    failsWithoutCommit(root)(Iceberg.compactTable(root))
  }

  test("an update of a damaged data file commits nothing") {
    val root = create()
    dataFiles(root).foreach(damage(_, "country"))
    failsWithoutCommit(root)(
      Iceberg.updateRows(root, col("id") === 1L)((r: Map[String, Any]) => r.updated("item", "x"))
    )
  }

  test("damaged row IDs are not copied") {
    val root                         = create(v3)
    def rename(to: String, id: Long) =
      Iceberg.updateRows(root, col("id") === id)((r: Map[String, Any]) => r.updated("item", to))
    // Both updated files store their rows' IDs
    rename("x", 1L) shouldBe 1L
    rename("y", 3L) shouldBe 1L
    dataFiles(root).foreach(damage(_, "_row_id"))
    failsWithoutCommit(root)(rename("z", 1L))
    failsWithoutCommit(root)(Iceberg.compactTable(root))
    Iceberg.compactTable(root, unverified).rows > 0 shouldBe true
  }

  test("a delete that a damaged column decides commits nothing") {
    val root = create()
    dataFiles(root).foreach(damage(_, "item"))
    failsWithoutCommit(root)(Iceberg.deleteRows(root, col("item") === "apple"))
    // Other columns aren't read
    Iceberg.deleteRows(root, col("id") === 1L) shouldBe 1L
  }

  test("a damaged position-delete file fails every read") {
    val root = create()
    Iceberg.deleteRows(root, col("id") === 2L) shouldBe 1L
    val deletes = storedFiles(root).filter(p =>
      p.endsWith(".parquet") && !dataFiles(root).exists(_.path == p)
    )
    deletes.size shouldBe 1
    deletes.foreach(p => damage(IOPath.parse(p), "pos"))
    intercept[ParquetException](ids(root)).getMessage shouldContain "CRC"
    failsWithoutCommit(root)(Iceberg.compactTable(root, unverified))
  }

end IcebergChecksumTest
