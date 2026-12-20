package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.cloud.parquet.ParquetDataset.Listed
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets

// A checkpoint whose files carry deletion vectors; an inline descriptor has no offset
case class DvDescriptor(
    storageType: String,
    pathOrInlineDv: String,
    offset: Option[Int],
    sizeInBytes: Int,
    cardinality: Long
) derives Weaver

case class DvCpAdd(
    path: String,
    partitionValues: Map[String, String],
    size: Long,
    deletionVector: Option[DvDescriptor]
) derives Weaver

case class DvSale(id: Long, item: String, country: Option[String]) derives Weaver

case class DvCpRemove(path: String, deletionVector: Option[DvDescriptor]) derives Weaver

case class DvCpRow(
    add: Option[DvCpAdd],
    remove: Option[DvCpRemove],
    protocol: Option[CpProtocol],
    metaData: Option[CpMetaData]
) derives Weaver

/**
  * Overwrites of Delta tables whose files have deletion vectors: a `remove` repeats the descriptor
  * of the file it removes, since a file is the pair of its path and its deletion vector
  */
class DeltaDeletionVectorTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def obj(json: String): JSONObject =
    JSON.parse(json) match
      case o: JSONObject =>
        o
      case _ =>
        fail(s"not an object: ${json}")

  // The descriptor examples of the Delta protocol
  private val inlineDv =
    """{"storageType":"i","pathOrInlineDv":"wi5b=000010000siXQKl0rr91000f55c8Xg0@@D72lkbi5=-{L","sizeInBytes":40,"cardinality":6}"""

  private val diskDv =
    """{"storageType":"u","pathOrInlineDv":"ab^-aqEH.-t@S}K{vb[*k^","offset":4,"sizeInBytes":40,"cardinality":6}"""

  private val diskDv2 =
    """{"storageType":"u","pathOrInlineDv":"ab^-aqEH.-t@S}K{vb[*k^","offset":52,"sizeInBytes":40,"cardinality":7}"""

  private val dvProtocol =
    """{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors"],"writerFeatures":["deletionVectors"]}"""

  private val schemaString =
    """{"type":"struct","fields":[{"name":"id","type":"long","nullable":false,"metadata":{}},{"name":"item","type":"string","nullable":false,"metadata":{}},{"name":"country","type":"string","nullable":true,"metadata":{}}]}"""

  private def metaLine: String = metaLine("{}")

  private def metaLine(configuration: String): String =
    s"""{"metaData":{"id":"t","format":{"provider":"parquet","options":{}},"schemaString":${JSONString(
        schemaString
      ).toJSON},"partitionColumns":["country"],"configuration":${configuration}}}"""

  private def partition(country: String): String =
    if country == null then
      """{"country":null}"""
    else
      s"""{"country":"${country}"}"""

  private def addLine(path: String, country: String, dv: String = null): String =
    val d = Option(dv).map(x => s""","deletionVector":${x}""").getOrElse("")
    s"""{"add":{"path":"${path}","partitionValues":${partition(
        country
      )},"size":10,"modificationTime":0,"dataChange":true${d}}}"""

  private def removeLine(path: String, country: String, dv: String = null): String =
    val d = Option(dv).map(x => s""","deletionVector":${x}""").getOrElse("")
    s"""{"remove":{"path":"${path}","deletionTimestamp":0,"dataChange":true,"extendedFileMetadata":true,"partitionValues":${partition(
        country
      )},"size":10${d}}}"""

  /**
    * A DELETE that keeps the file: its new descriptor first, as the order in a commit isn't fixed
    */
  private def dmlLines(path: String, country: String, from: String, to: String): String = Seq(
    addLine(path, country, to),
    removeLine(path, country, from)
  ).mkString("\n")

  private def replay(
      checkpoint: Option[Array[Byte]],
      commits: Seq[String],
      forWrite: Boolean
  ): DeltaLog.Snapshot =
    val first = checkpoint.size.toLong - 1
    val plan  = DeltaLog.LogPlan(
      first + commits.size,
      checkpoint.toSeq.map(_ => Listed("cp.parquet", -1L, Seq("cp.parquet"))),
      commits.indices.map(i => Listed(s"${i}.json", -1L, Seq(s"${i}.json")))
    )
    DeltaLog.replay("t/", plan, checkpoint.toSeq ++ commits.map(utf8), forWrite)

  private def dvOf(s: DeltaLog.Snapshot, path: String): Option[String] = s
    .files
    .find(_.path == path)
    .getOrElse(fail(s"${path} isn't live"))
    .deletionVector
    .map(_.toJSON)

  test("replay keeps each file's deletion vector, by path and unique ID") {
    val commits = Seq(
      Seq(
        s"""{"protocol":${dvProtocol}}""",
        metaLine,
        addLine("a.parquet", "JP"),
        addLine("b.parquet", "US")
      ).mkString("\n"),
      dmlLines("a.parquet", "JP", null, inlineDv),
      dmlLines("b.parquet", "US", null, diskDv),
      dmlLines("b.parquet", "US", diskDv, diskDv2)
    )
    val s = replay(None, commits, forWrite = true)
    s.files.map(_.path).sorted shouldBe Seq("a.parquet", "b.parquet")
    dvOf(s, "a.parquet") shouldBe Some(obj(inlineDv).toJSON)
    dvOf(s, "b.parquet") shouldBe Some(obj(diskDv2).toJSON)
    DeltaLog.uniqueId(obj(diskDv2)) shouldBe "uab^-aqEH.-t@S}K{vb[*k^@52"
    DeltaLog.uniqueId(obj(inlineDv)) shouldBe "iwi5b=000010000siXQKl0rr91000f55c8Xg0@@D72lkbi5=-{L"
    // Reads still refuse deletion vectors
    intercept[ParquetException] {
      replay(None, commits, forWrite = false)
    }.getMessage shouldContain "deletionVectors"
  }

  test("a checkpoint's tombstones don't drop its live files") {
    val inline = DvDescriptor(
      "i",
      "wi5b=000010000siXQKl0rr91000f55c8Xg0@@D72lkbi5=-{L",
      None,
      40,
      6
    )
    val disk = DvDescriptor("u", "ab^-aqEH.-t@S}K{vb[*k^", Some(4), 40, 6)
    def row(add: DvCpAdd = null, remove: DvCpRemove = null) = DvCpRow(
      Option(add),
      Option(remove),
      None,
      None
    )
    val cp = Parquet.writeBytes(
      Seq(
        DvCpRow(None, None, Some(CpProtocol(3, 7)), None),
        DvCpRow(None, None, None, Some(CpMetaData("t", schemaString, Seq("country")))),
        row(add = DvCpAdd("a.parquet", Map("country" -> "JP"), 10, Some(inline))),
        row(add = DvCpAdd("c.parquet", Map("country" -> "JP"), 10, None)),
        // Tombstones of earlier descriptors, and one with the same key as a live file
        row(remove = DvCpRemove("a.parquet", None)),
        row(remove = DvCpRemove("a.parquet", Some(disk))),
        row(remove = DvCpRemove("c.parquet", None))
      )
    )
    val s = replay(Some(cp), Seq.empty, forWrite = true)
    s.files.map(_.path).sorted shouldBe Seq("a.parquet", "c.parquet")
    // The checkpoint's null offset isn't part of the descriptor
    dvOf(s, "a.parquet") shouldBe Some(obj(inlineDv).toJSON)
    dvOf(s, "c.parquet") shouldBe None
  }

  // ---- Overwrites ----

  private val rows = Seq(DvSale(1, "apple", Some("JP")), DvSale(2, "banana", Some("US")))

  private val asDelta = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Delta)
    .withPartitionBy("country")

  private def commitPath(root: String, v: Long): IOPath = IOPath.parse(
    s"${root}/_delta_log/${DeltaWrite.commitName(v)}"
  )

  private def actionsOf(bytes: Array[Byte], kind: String): Seq[JSONObject] = DeltaLog
    .actions(bytes, "test")
    .flatMap(
      _.get(kind)
        .collect { case o: JSONObject =>
          o
        }
    )

  private def pathOf(adds: Seq[JSONObject], country: String): String = adds
    .collectFirst {
      case a if DeltaLog.partitionValues(a).get("country").contains(country) =>
        a.get("path")
          .collect { case JSONString(p) =>
            p
          }
          .get
    }
    .getOrElse(fail(s"no file for ${country}"))

  /**
    * A deletion-vector table with a JP file (inline descriptor), a US file (on-disk descriptor),
    * and a KR file without one. Returns the root and the data file path of each country.
    */
  private def dvTable(configuration: String = "{}"): (String, Map[String, String]) =
    val dir = FileSystem.createTempDirectory("uni-delta-dv")
    dirs = dir :: dirs
    val root = dir.resolve("sales").path
    FileSystem.createDirectory(IOPath.parse(root))
    FileSystem.createDirectory(IOPath.parse(s"${root}/_delta_log"))
    FileSystem.writeBytes(
      commitPath(root, 0),
      utf8(s"""{"protocol":${dvProtocol}}\n${metaLine(configuration)}\n""")
    )
    Parquet.writeDataset(
      root,
      rows :+ DvSale(3, "cherry", Some("KR")),
      asDelta.withMode(ParquetWriteMode.Append)
    )
    val adds  = actionsOf(FileSystem.readBytes(commitPath(root, 1)), "add")
    val paths = Seq("JP", "US", "KR").map(c => c -> pathOf(adds, c)).toMap
    FileSystem.writeBytes(commitPath(root, 2), utf8(dmlLines(paths("JP"), "JP", null, inlineDv)))
    FileSystem.writeBytes(
      commitPath(root, 3),
      utf8(Seq(removeLine(paths("US"), "US"), addLine(paths("US"), "US", diskDv)).mkString("\n"))
    )
    (root, paths)

  private def removed(root: String, v: Long): Map[String, Option[String]] =
    actionsOf(FileSystem.readBytes(commitPath(root, v)), "remove")
      .map { r =>
        r.get("path")
          .collect { case JSONString(p) =>
            p
          }
          .get -> DeltaLog.deletionVector(r).map(_.toJSON)
      }
      .toMap

  test("an overwrite removes files with the deletion vectors they have") {
    val (root, paths) = dvTable()
    Parquet.writeDataset(
      root,
      Seq(DvSale(9, "fig", Some("JP"))),
      asDelta.withMode(ParquetWriteMode.Overwrite)
    )
    removed(root, 4) shouldBe
      Map(
        paths("JP") -> Some(obj(inlineDv).toJSON),
        paths("US") -> Some(obj(diskDv).toJSON),
        paths("KR") -> None
      )
    val rm = actionsOf(FileSystem.readBytes(commitPath(root, 4)), "remove")
    rm.foreach { r =>
      r.get("extendedFileMetadata") shouldBe Some(JSONBoolean(true))
      // The fake DML commits record size 10 for the files they gave a deletion vector
      if DeltaLog.deletionVector(r).isDefined then
        r.get("size") shouldBe Some(JSONLong(10))
    }
  }

  test("an overwrite of partitions removes only their files, with their deletion vectors") {
    val (root, paths) = dvTable()
    Parquet.writeDataset(
      root,
      Seq(DvSale(9, "fig", Some("JP"))),
      asDelta.withMode(ParquetWriteMode.OverwritePartitions)
    )
    removed(root, 4) shouldBe Map(paths("JP") -> Some(obj(inlineDv).toJSON))
  }

  test("an overwrite that loads from Uni's checkpoint keeps the deletion vectors") {
    val (root, paths) = dvTable("""{"delta.checkpointInterval":"4"}""")
    Parquet.writeDataset(
      root,
      Seq(DvSale(4, "durian", Some("KR"))),
      asDelta.withMode(ParquetWriteMode.Append)
    )
    FileSystem.exists(IOPath.parse(s"${root}/_delta_log/${DeltaCheckpoint.fileName(4)}")) shouldBe
      true
    // Only the checkpoint holds the descriptors now
    (0 to 3).foreach(v => FileSystem.delete(commitPath(root, v)) shouldBe true)
    Parquet.writeDataset(
      root,
      Seq(DvSale(9, "fig", Some("JP"))),
      asDelta.withMode(ParquetWriteMode.Overwrite)
    )
    removed(root, 5).collect { case (p, Some(dv)) =>
      p -> dv
    } shouldBe Map(paths("JP") -> obj(inlineDv).toJSON, paths("US") -> obj(diskDv).toJSON)
    removed(root, 5).size shouldBe 4
  }

  // ---- Conflicts ----

  private val bucketRoot = "s3://lake/sales"

  private def bucketCommit(v: Long): String =
    s"${bucketRoot}/_delta_log/${DeltaWrite.commitName(v)}"

  /**
    * Creates a table in a store, then runs an overwrite of JP rows while another writer commits
    * version 1 with `lines(jpPath)`. Returns the overwrite's error message.
    */
  private def raced(mode: ParquetWriteMode)(lines: String => String): Rx[String] =
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, rows, asDelta)
      .flatMap { _ =>
        val jp = pathOf(actionsOf(store.getObject(bucketCommit(0)).get, "add"), "JP")
        store.beforeCreate =
          uri =>
            if uri.toString.endsWith(DeltaWrite.commitName(1)) &&
              store.getObject(uri.toString).isEmpty
            then
              store.putObject(bucketCommit(1), utf8(lines(jp)))
        Parquet
          .writeDatasetAsync(
            store,
            bucketRoot,
            Seq(DvSale(9, "fig", Some("JP"))),
            asDelta.withMode(mode)
          )
          .map(_ => "committed")
          .recover { case e: ParquetException =>
            e.getMessage
          }
          .map { msg =>
            store.beforeCreate = _ => ()
            msg
          }
      }

  test("an overwrite fails when another writer adds a deletion vector to a file it replaces") {
    raced(ParquetWriteMode.Overwrite)(jp => dmlLines(jp, "JP", null, diskDv)).map { msg =>
      msg shouldContain "which this overwrite would drop"
    }
  }

  test("a partition overwrite fails when another writer adds a deletion vector in it") {
    raced(ParquetWriteMode.OverwritePartitions)(jp => dmlLines(jp, "JP", null, inlineDv)).map {
      msg =>
        msg shouldContain "in a partition this write replaces"
    }
  }

  test("a partition overwrite fails on a remove of its file without partition values") {
    raced(ParquetWriteMode.OverwritePartitions)(jp =>
      s"""{"remove":{"path":"${jp}","deletionTimestamp":0,"dataChange":true}}"""
    ).map { msg =>
      msg shouldContain "in a partition this write replaces"
    }
  }

  test("a partition overwrite commits after a deletion vector change in another partition") {
    raced(ParquetWriteMode.OverwritePartitions)(_ =>
      dmlLines("country=US/other.parquet", "US", null, inlineDv)
    ).map { msg =>
      msg shouldBe "committed"
    }
  }

end DeltaDeletionVectorTest
