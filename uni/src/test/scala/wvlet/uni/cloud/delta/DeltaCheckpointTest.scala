package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.nio.charset.StandardCharsets

/** Checkpoints the Delta writer adds every `delta.checkpointInterval` commits */
class DeltaCheckpointTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newDir(): IOPath =
    val root = FileSystem.createTempDirectory("uni-delta-checkpoint")
    dirs = root :: dirs
    root

  private val asDelta = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Delta)
    .withPartitionBy("country")

  private val append = asDelta.withMode(ParquetWriteMode.Append)

  private def sale(id: Long): DwSale = DwSale(
    id,
    s"item${id}",
    Some(
      if id % 2 == 0 then
        "JP"
      else
        "US"
    )
  )

  private def read(root: String): Seq[DwSale] =
    val ds = Parquet.dataset(
      root,
      ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Delta)
    )
    try ds.readAs[DwSale]().toSeq.sortBy(_.id)
    finally ds.close()

  private def logPath(root: String, name: String): IOPath = IOPath.parse(
    s"${root}/_delta_log/${name}"
  )

  private def exists(root: String, name: String): Boolean = FileSystem.exists(logPath(root, name))

  private def checkpointRows(bytes: Array[Byte]): Seq[JSONObject] = Parquet.readJson(bytes)

  /** The non-null action of each checkpoint row, as (kind, action) */
  private def actionsOf(rows: Seq[JSONObject]): Seq[(String, JSONObject)] = rows.flatMap(
    _.v
      .collect { case (k, o: JSONObject) =>
        k -> o
      }
  )

  private def lastCheckpointVersion(root: String): Option[Long] = DeltaCheckpoint
    .lastCheckpointVersion(FileSystem.readBytes(logPath(root, DeltaCheckpoint.LastCheckpoint)))

  private def writeLog(root: String, version: Long, lines: String*): Unit =
    FileSystem.createDirectoryIfNotExists(IOPath.parse(s"${root}/_delta_log"))
    FileSystem.writeBytes(
      logPath(root, DeltaWrite.commitName(version)),
      lines.mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8)
    )

  private val schemaString =
    """{"type":"struct","fields":[{"name":"id","type":"long","nullable":false,"metadata":{}},{"name":"item","type":"string","nullable":false,"metadata":{}},{"name":"country","type":"string","nullable":true,"metadata":{}}]}"""

  private def metaData(config: (String, String)*): String =
    JSONObject(
      Seq(
        "metaData" ->
          JSONObject(
            Seq(
              "id"     -> JSONString("t"),
              "format" ->
                JSONObject(
                  Seq("provider" -> JSONString("parquet"), "options" -> JSONObject(Seq.empty))
                ),
              "schemaString"     -> JSONString(schemaString),
              "partitionColumns" -> JSONArray(IndexedSeq(JSONString("country"))),
              "configuration"    -> JSONObject(config.map((k, v) => k -> JSONString(v)))
            )
          )
      )
    ).toJSON

  private val plainProtocol = """{"protocol":{"minReaderVersion":1,"minWriterVersion":2}}"""

  test("write a checkpoint every 10 commits that serves reads on its own") {
    val root = newDir().resolve("t").path
    Parquet.writeDataset(root, Seq(sale(0)), asDelta)
    (1 to 9).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    exists(root, DeltaCheckpoint.fileName(9)) shouldBe false
    exists(root, DeltaCheckpoint.LastCheckpoint) shouldBe false
    Parquet.writeDataset(root, Seq(sale(10)), append)
    exists(root, DeltaCheckpoint.fileName(10)) shouldBe true
    lastCheckpointVersion(root) shouldBe Some(10L)

    val rows = actionsOf(
      checkpointRows(FileSystem.readBytes(logPath(root, DeltaCheckpoint.fileName(10))))
    )
    rows.map(_._1).count(_ == "add") shouldBe 11
    rows.map(_._1).toSet shouldBe Set("protocol", "metaData", "add")
    // Checkpoint rows are not data changes, and keep the stats and partition values
    rows
      .collect { case ("add", a) =>
        a
      }
      .foreach { a =>
        a.get("dataChange") shouldBe Some(JSONBoolean(false))
        a.get("stats") shouldMatch { case Some(JSONString(_)) =>
        }
        a.get("partitionValues") shouldMatch {
          case Some(JSONObject(Seq(("country", JSONString(_))))) =>
        }
      }

    // Only the checkpoint can serve the table once the commits up to it are gone
    (0 to 10).foreach(v => FileSystem.delete(logPath(root, DeltaWrite.commitName(v))))
    read(root) shouldBe (0 to 10).map(i => sale(i))
    // A write plans from the checkpoint too
    Parquet.writeDataset(root, Seq(sale(11)), append)
    read(root) shouldBe (0 to 11).map(i => sale(i))
  }

  test("follow the table's delta.checkpointInterval") {
    val root = newDir().resolve("t").path
    writeLog(root, 0, plainProtocol, metaData("delta.checkpointInterval" -> "3"))
    (1 to 3).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    exists(root, DeltaCheckpoint.fileName(2)) shouldBe false
    exists(root, DeltaCheckpoint.fileName(3)) shouldBe true
  }

  test("parse retention intervals, and keep every tombstone for one that doesn't parse") {
    DeltaCheckpoint.parseInterval("interval 1 week") shouldBe Some(7L * 24 * 3600 * 1000)
    DeltaCheckpoint.parseInterval("interval 2 days 12 hours") shouldBe Some(60L * 3600 * 1000)
    DeltaCheckpoint.parseInterval("30 minutes") shouldBe Some(30L * 60 * 1000)
    DeltaCheckpoint.parseInterval("interval one week") shouldBe None
    DeltaCheckpoint.parseInterval("") shouldBe None
  }

  test("keep deletion vectors, tags, the latest txn, and unexpired tombstones") {
    val root = newDir().resolve("t").path
    val now  = System.currentTimeMillis()
    writeLog(
      root,
      0,
      """{"protocol":{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors"],"writerFeatures":["deletionVectors"]}}""",
      metaData("delta.checkpointInterval" -> "2"),
      """{"txn":{"appId":"stream-1","version":5,"lastUpdated":1}}""",
      """{"add":{"path":"country=JP/a.parquet","partitionValues":{"country":"JP"},"size":10,"modificationTime":1,"dataChange":true,"stats":"{\"numRecords\":3}","tags":{"INSERTION_TIME":"1"},"deletionVector":{"storageType":"u","pathOrInlineDv":"ab^-aqEH.-t@S}K{vb[*k^","offset":1,"sizeInBytes":36,"cardinality":2}}}"""
    )
    writeLog(
      root,
      1,
      """{"txn":{"appId":"stream-1","version":6,"lastUpdated":2}}""",
      s"""{"remove":{"path":"country=US/recent.parquet","deletionTimestamp":${now -
          1000},"dataChange":true}}""",
      """{"remove":{"path":"country=US/expired.parquet","deletionTimestamp":1,"dataChange":true}}""",
      """{"remove":{"path":"country=US/untimed.parquet","dataChange":true}}"""
    )
    Parquet.writeDataset(root, Seq(sale(1)), append)

    val bytes = FileSystem.readBytes(logPath(root, DeltaCheckpoint.fileName(2)))
    val rows  = actionsOf(checkpointRows(bytes))
    rows.collect { case ("txn", t) =>
      t.get("version")
    } shouldBe Seq(Some(JSONLong(6)))
    rows
      .collect { case ("remove", r) =>
        r.get("path")
      }
      .toSet shouldBe
      Set(
        Some(JSONString("country=US/recent.parquet")),
        Some(JSONString("country=US/untimed.parquet"))
      )
    val dvAdd =
      rows
        .collect {
          case ("add", a) if a.get("path").contains(JSONString("country=JP/a.parquet")) =>
            a
        }
        .head
    dvAdd.get("tags") shouldBe Some(JSONObject(Seq("INSERTION_TIME" -> JSONString("1"))))
    dvAdd.get("deletionVector") shouldMatch { case Some(dv: JSONObject) =>
      dv.get("storageType") shouldBe Some(JSONString("u"))
      dv.get("pathOrInlineDv") shouldBe Some(JSONString("ab^-aqEH.-t@S}K{vb[*k^"))
      dv.get("offset") shouldBe Some(JSONLong(1))
      dv.get("sizeInBytes") shouldBe Some(JSONLong(36))
      dv.get("cardinality") shouldBe Some(JSONLong(2))
    }
    rows.collect { case ("protocol", p) =>
      p.get("readerFeatures")
    } shouldBe Seq(Some(JSONArray(IndexedSeq(JSONString("deletionVectors")))))
    // Spark's physical types
    val schema = Parquet.open(bytes).schema.toString
    schema shouldContain "int32 minReaderVersion"
    schema shouldContain "int32 offset"
    schema shouldContain "int32 sizeInBytes"
    schema shouldContain "int64 cardinality"
  }

  test("a checkpoint's remove doesn't cancel its add in the next checkpoint") {
    val root = newDir().resolve("t").path
    writeLog(root, 0, plainProtocol, metaData("delta.checkpointInterval" -> "2"))
    Parquet.writeDataset(root, Seq(sale(1)), append)
    Parquet.writeDataset(root, Seq(sale(2)), append)

    // The same checkpoint, with a tombstone of a live file after its add
    val path = logPath(root, DeltaCheckpoint.fileName(2))
    def actions(version: Long): Seq[(String, JSONObject)] = actionsOf(
      checkpointRows(FileSystem.readBytes(logPath(root, DeltaCheckpoint.fileName(version))))
    )
    def objectOf(kind: String): JSONObject = actions(2).find(_._1 == kind).get._2
    val state                              = DeltaLog.LogState()
    actions(2)
      .filter(_._1 == "add")
      .foreach { (_, a) =>
        val key = (a.get("path").toString, "")
        state.adds(key) = a
        state.removes(key) = JSONObject(
          Seq("path" -> a.get("path").get, "dataChange" -> JSONBoolean(true))
        )
      }
    FileSystem.writeBytes(
      path,
      DeltaCheckpoint.build(objectOf("protocol"), objectOf("metaData"), state, 0).bytes
    )
    actions(2).map(_._1).sorted shouldBe
      Seq("add", "add", "metaData", "protocol", "remove", "remove")
    read(root) shouldBe Seq(sale(1), sale(2))

    (3 to 4).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    actions(4).map(_._1).sorted shouldBe Seq("add", "add", "add", "add", "metaData", "protocol")
    read(root) shouldBe (1 to 4).map(i => sale(i))
  }

  test("build on a checkpoint that delta-rs wrote") {
    val root  = newDir()
    val table = root.resolve("points")
    ParquetDataset
      .listLocal(TestFiles.path("delta/checkpoint"))
      .foreach { l =>
        val to = table.resolve(l.segments.mkString("/"))
        to.parent.foreach(FileSystem.createDirectoryIfNotExists)
        FileSystem.writeBytes(to, FileSystem.readBytes(IOPath.parse(l.path)))
      }
    val opts = ParquetDatasetWriteOptions
      .default
      .withTableFormat(ParquetTableFormat.Delta)
      .withMode(ParquetWriteMode.Append)
    val before =
      val ds = Parquet.dataset(table.path)
      try ds.readAs[DeltaPoint]().toSeq
      finally ds.close()
    (5 to 10).foreach(i =>
      Parquet.writeDataset(table.path, Seq(DeltaPoint(100 + i, i.toDouble)), opts)
    )
    exists(table.path, DeltaCheckpoint.fileName(10)) shouldBe true
    (0 to 10).foreach(v => FileSystem.deleteIfExists(logPath(table.path, DeltaWrite.commitName(v))))
    FileSystem.delete(logPath(table.path, DeltaCheckpoint.fileName(2)))
    val ds = Parquet.dataset(table.path)
    try
      ds.readAs[DeltaPoint]().toSeq.sortBy(_.id) shouldBe
        (before ++ (5 to 10).map(i => DeltaPoint(100 + i, i.toDouble))).sortBy(_.id)
    finally ds.close()
  }

  /** Gives the checkpoint's pages of an action a CRC that doesn't match them */
  private def damageCheckpoint(root: String, version: Long, action: String): Unit =
    val path = logPath(root, DeltaCheckpoint.fileName(version))
    val good = FileSystem.readBytes(path)
    PageChecksumTest.pages(good).exists(_.column == action) shouldBe true
    FileSystem.writeBytes(path, PageChecksumTest.damaged(good)(_.column == action))

  private def failsOnCheckpoint(version: Long)(body: => Any): Unit =
    val e = intercept[ParquetException](body)
    e.getMessage shouldContain DeltaCheckpoint.fileName(version)
    e.getMessage shouldContain "CRC"

  test("a damaged checkpoint fails reads and writes") {
    for action <- Seq("add", "metaData", "protocol") do
      val root = newDir().resolve("t").path
      writeLog(root, 0, plainProtocol, metaData("delta.checkpointInterval" -> "2"))
      (1 to 2).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
      damageCheckpoint(root, 2, action)
      failsOnCheckpoint(2)(read(root))
      failsOnCheckpoint(2)(Parquet.writeDataset(root, Seq(sale(3)), append))
      exists(root, DeltaWrite.commitName(3)) shouldBe false
      // The commits still hold the whole log
      FileSystem.delete(logPath(root, DeltaCheckpoint.fileName(2)))
      read(root) shouldBe Seq(sale(1), sale(2))
  }

  test("damaged txn actions are not copied into the next checkpoint") {
    val root = newDir().resolve("t").path
    writeLog(
      root,
      0,
      plainProtocol,
      metaData("delta.checkpointInterval" -> "2"),
      """{"txn":{"appId":"stream-1","version":5,"lastUpdated":1}}"""
    )
    (1 to 2).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    damageCheckpoint(root, 2, "txn")
    // Reads don't use them, nor does a write that adds no checkpoint
    read(root) shouldBe Seq(sale(1), sale(2))
    Parquet.writeDataset(root, Seq(sale(3)), append)
    failsOnCheckpoint(2)(Parquet.writeDataset(root, Seq(sale(4)), append))
    exists(root, DeltaWrite.commitName(4)) shouldBe false
    exists(root, DeltaCheckpoint.fileName(4)) shouldBe false
  }

  test("keep a newer _last_checkpoint, and load with a stale or missing one") {
    val root = newDir().resolve("t").path
    writeLog(root, 0, plainProtocol, metaData("delta.checkpointInterval" -> "2"))
    FileSystem.writeBytes(
      logPath(root, DeltaCheckpoint.LastCheckpoint),
      """{"version":40,"size":1}""".getBytes(StandardCharsets.UTF_8)
    )
    (1 to 2).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    exists(root, DeltaCheckpoint.fileName(2)) shouldBe true
    lastCheckpointVersion(root) shouldBe Some(40L)
    read(root) shouldBe Seq(sale(1), sale(2))

    // A hint that doesn't parse counts as absent
    FileSystem.writeBytes(
      logPath(root, DeltaCheckpoint.LastCheckpoint),
      "{".getBytes(StandardCharsets.UTF_8)
    )
    (3 to 4).foreach(i => Parquet.writeDataset(root, Seq(sale(i)), append))
    lastCheckpointVersion(root) shouldBe Some(4L)

    FileSystem.delete(logPath(root, DeltaCheckpoint.LastCheckpoint))
    read(root) shouldBe (1 to 4).map(i => sale(i))
  }

  // ---- Object stores ----

  private val bucketRoot = "s3://lake/sales"
  private val logPrefix  = s"${bucketRoot}/_delta_log/"

  private def storeWithTable(interval: Int): MemoryObjectStore =
    val store = MemoryObjectStore()
    store.putObject(
      s"${logPrefix}${DeltaWrite.commitName(0)}",
      s"${plainProtocol}\n${metaData("delta.checkpointInterval" -> interval.toString)}\n".getBytes(
        StandardCharsets.UTF_8
      )
    )
    store

  private def otherAppend(store: MemoryObjectStore, v: Long, name: String): Unit = store.putObject(
    s"${logPrefix}${DeltaWrite.commitName(v)}",
    s"""{"add":{"path":"country=KR/${name}","partitionValues":{"country":"KR"},"size":1,"modificationTime":0,"dataChange":true}}\n"""
      .getBytes(StandardCharsets.UTF_8)
  )

  private def checkpointPaths(store: MemoryObjectStore, v: Long): Seq[String] = actionsOf(
    checkpointRows(store.getObject(s"${logPrefix}${DeltaCheckpoint.fileName(v)}").get)
  ).collect { case ("add", a) =>
      a.get("path")
    }
    .collect { case Some(JSONString(p)) =>
      p
    }

  test("a checkpoint after a retry holds its own version, not a later commit") {
    val store = storeWithTable(interval = 2)
    store.beforeCreate =
      uri =>
        val key = uri.toString
        if key.endsWith(DeltaWrite.commitName(1)) && store.getObject(key).isEmpty then
          // Lose version 1, so this write lands at 2 after a retry
          otherAppend(store, 1, "first.parquet")
        else if key.endsWith(DeltaWrite.commitName(2)) &&
          store.getObject(s"${logPrefix}${DeltaWrite.commitName(3)}").isEmpty
        then
          // Version 3 is listed by the time the checkpoint of 2 reads the log
          otherAppend(store, 3, "later.parquet")
    Parquet
      .writeDatasetAsync(store, bucketRoot, Seq(sale(1)), append)
      .map { _ =>
        store.beforeCreate = _ => ()
        val paths = checkpointPaths(store, 2)
        paths.size shouldBe 2
        paths shouldContain "country=KR/first.parquet"
        paths.exists(_.contains("later")) shouldBe false
      }
  }

  test("skip a checkpoint another writer already wrote") {
    val store = storeWithTable(interval = 1)
    val other = "other writer".getBytes(StandardCharsets.UTF_8)
    store.beforeCreate =
      uri =>
        if uri.toString.endsWith(DeltaCheckpoint.fileName(1)) then
          store.putObject(uri.toString, other)
    Parquet
      .writeDatasetAsync(store, bucketRoot, Seq(sale(1)), append)
      .map { _ =>
        store.beforeCreate = _ => ()
        store
          .getObject(s"${logPrefix}${DeltaCheckpoint.fileName(1)}")
          .map(String(_, StandardCharsets.UTF_8)) shouldBe Some("other writer")
        store.getObject(s"${logPrefix}${DeltaCheckpoint.LastCheckpoint}") shouldBe None
      }
  }

  test("a failed checkpoint keeps the commit") {
    val store = storeWithTable(interval = 1)
    store.beforeCreate =
      uri =>
        if uri.toString.endsWith(DeltaCheckpoint.fileName(1)) then
          throw java.io.IOException("checkpoint upload failed")
    Parquet
      .writeDatasetAsync(store, bucketRoot, Seq(sale(1)), append)
      .flatMap { _ =>
        store.beforeCreate = _ => ()
        store.getObject(s"${logPrefix}${DeltaCheckpoint.fileName(1)}") shouldBe None
        Parquet.datasetAsync(store, bucketRoot).flatMap(_.readAllAsync[DwSale]())
      }
      .map(_ shouldBe Seq(sale(1)))
  }

  test("a checkpoint that fails to build keeps the async commit") {
    val store = MemoryObjectStore()
    // A deletion vector offset that isn't a number can't be written as INT32
    store.putObject(
      s"${logPrefix}${DeltaWrite.commitName(0)}",
      Seq(
        """{"protocol":{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors"],"writerFeatures":["deletionVectors"]}}""",
        metaData("delta.checkpointInterval" -> "1"),
        """{"add":{"path":"country=JP/a.parquet","partitionValues":{"country":"JP"},"size":10,"modificationTime":1,"dataChange":true,"deletionVector":{"storageType":"u","pathOrInlineDv":"x","offset":"not a number","sizeInBytes":1,"cardinality":1}}}"""
      ).mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8)
    )
    Parquet
      .writeDatasetAsync(store, bucketRoot, Seq(sale(1)), append)
      .map { _ =>
        store.getObject(s"${logPrefix}${DeltaWrite.commitName(1)}").isDefined shouldBe true
        store.getObject(s"${logPrefix}${DeltaCheckpoint.fileName(1)}") shouldBe None
      }
  }

end DeltaCheckpointTest
