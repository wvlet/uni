package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import java.time.LocalDate

case class IcebergAvroName(id: Long, `event-date`: LocalDate, `1st`: String) derives Weaver

/** Partition fields whose names Avro doesn't allow */
class IcebergAvroNamesTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val rows = Seq(
    IcebergAvroName(1, d1, "a"),
    IcebergAvroName(2, d1, "a"),
    IcebergAvroName(3, d2, "a")
  )

  private def newTable(): String =
    val root = newRoot()
    Parquet.writeDataset(
      root,
      rows,
      ParquetDatasetWriteOptions
        .default
        .withTableFormat(ParquetTableFormat.Iceberg)
        .withPartitionBy("event-date", "1st")
    )
    root

  private def readRows(root: String): Seq[IcebergAvroName] =
    val ds = Parquet.dataset(root)
    try ds.readAs[IcebergAvroName]().toSeq.sortBy(_.id)
    finally ds.close()

  private def manifests(root: String): Seq[IOPath] = FileSystem
    .list(IOPath.parse(s"${root}/metadata"))
    .filter(p => p.path.endsWith(".avro") && !p.path.contains("snap-"))

  /** The names and `iceberg-field-name`s of a manifest's partition record */
  private def partitionNames(manifest: IOPath): Seq[(String, Option[String])] =
    val c = Avro.read(FileSystem.readBytes(manifest), manifest.path)
    JSON
      .parse(IcebergWrite.partitionTypeOf(c, manifest.path))
      .asInstanceOf[JSONObject]
      .get("fields") match
      case Some(JSONArray(fields)) =>
        def text(f: JSONValue, key: String) = f
          .asInstanceOf[JSONObject]
          .get(key)
          .collect { case JSONString(s) =>
            s
          }
        fields.map(f => text(f, "name").get -> text(f, "iceberg-field-name"))
      case _ =>
        Seq.empty

  private val sanitized = Seq("event_x2Ddate" -> Some("event-date"), "_1st" -> Some("1st"))

  /** Turns a manifest into what Uni wrote before it sanitized names, keeping every length */
  private def unsanitize(manifest: IOPath): Unit =
    val latin1 = StandardCharsets.ISO_8859_1
    val text   = String(FileSystem.readBytes(manifest), latin1)
    val old    =
      sanitized.foldLeft(text) { case (t, (name, original)) =>
        val renamed = s""""name":"${name}""""
        val extra   = s""","iceberg-field-name":"${original.get}""""
        t.replace(renamed, s""""name":"${original.get}"""".padTo(renamed.length, ' '))
          .replace(extra, " " * extra.length)
      }
    FileSystem.writeBytes(manifest, old.getBytes(latin1))

  test("sanitize names as iceberg-java does") {
    // The names iceberg-java 1.11.0 gives
    Seq(
      "event-date"    -> "event_x2Ddate",
      "1st"           -> "_1st",
      "a.b"           -> "a_x2Eb",
      "a b"           -> "a_x20b",
      "x\ud83d\ude00" -> "x_xD83D_xDE00",
      "\u65e5\u4ed8"  -> "\u65e5\u4ed8",
      "caf\u00e9"     -> "caf\u00e9",
      "\u0663a"       -> "_\u0663a",
      "a\u0663"       -> "a\u0663",
      "_ok"           -> "_ok"
    ).foreach { (name, expected) =>
      Avro.sanitize(name) shouldBe expected
    }
  }

  test("write names that Avro allows") {
    val root = newTable()
    manifests(root).map(partitionNames) shouldBe Seq(sanitized)
    readRows(root) shouldBe rows
  }

  test("read partition values that pyiceberg wrote under sanitized names") {
    readRows(TestFiles.path("iceberg/sanitized").path) shouldBe rows
  }

  test("count one changed partition when replacing files of another engine") {
    val root = hadoopCopy("sanitized")
    Iceberg.updateRows(root, col("id") === 3L)(_.updated("id", 30L)) shouldBe 1L
    summary(root, "changed-partition-count") shouldBe Some("1")
    readRows(root) shouldBe rows.init :+ IcebergAvroName(30, d2, "a")
    Parquet.writeDataset(
      root,
      Seq(IcebergAvroName(4, d1, "a")),
      ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Overwrite)
    )
    summary(root, "changed-partition-count") shouldBe Some("2")
    readRows(root) shouldBe Seq(IcebergAvroName(4, d1, "a"))
  }

  test("read manifests with the original names, and sanitize them when rewriting") {
    val root = newTable()
    val old  = manifests(root)
    old.foreach(unsanitize)
    old.map(partitionNames) shouldBe Seq(Seq("event-date" -> None, "1st" -> None))
    readRows(root) shouldBe rows

    Iceberg.deleteRows(root, col("id") === 1L) shouldBe 1L
    readRows(root) shouldBe rows.tail
    Parquet.writeDataset(
      root,
      Seq(IcebergAvroName(4, d1, "a")),
      ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Overwrite)
    )
    summary(root, "changed-partition-count") shouldBe Some("2")
    readRows(root) shouldBe Seq(IcebergAvroName(4, d1, "a"))
    val added = manifests(root).filterNot(old.contains)
    (added.size >= 2) shouldBe true
    added.foreach(m => partitionNames(m) shouldBe sanitized)
  }

end IcebergAvroNamesTest
