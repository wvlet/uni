package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.S3Config
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate

case class DwSale(id: Long, item: String, country: Option[String]) derives Weaver

case class DwDated(id: Long, dt: LocalDate, at: Instant) derives Weaver

case class DwOther(id: Long, label: String) derives Weaver

/** Writes Delta Lake tables and reads them back with the Delta reader */
class DeltaWriteTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): String =
    val root = FileSystem.createTempDirectory("uni-delta-write")
    dirs = root :: dirs
    root.resolve("sales").path

  private val asDelta = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Delta)
    .withPartitionBy("country")

  private val append = asDelta.withMode(ParquetWriteMode.Append)

  private val first = Seq(
    DwSale(1, "apple", Some("JP")),
    DwSale(2, "banana", None),
    DwSale(3, "cherry", Some("US"))
  )

  private val second = Seq(DwSale(4, "durian", Some("JP")))

  private def read(
      root: String,
      options: ParquetDatasetOptions = ParquetDatasetOptions.default
  ): Seq[DwSale] =
    val ds = Parquet.dataset(root, options.withTableFormat(ParquetTableFormat.Delta))
    try ds.readAs[DwSale]().toSeq.sortBy(_.id)
    finally ds.close()

  private def logFile(root: String, version: Long): String =
    s"${root}/_delta_log/${DeltaWrite.commitName(version)}"

  private def actions(bytes: Array[Byte]): Seq[JSONObject] = DeltaLog.actions(bytes, "test")

  private def logActions(root: String, version: Long): Seq[JSONObject] = actions(
    FileSystem.readBytes(IOPath.parse(logFile(root, version)))
  )

  private def kinds(as: Seq[JSONObject]): Seq[String] = as.flatMap(_.v.map(_._1))

  private def addsOf(as: Seq[JSONObject]): Seq[JSONObject] = as.flatMap(
    _.get("add")
      .collect { case o: JSONObject =>
        o
      }
  )

  private def str(o: JSONObject, key: String): String =
    o.get(key) match
      case Some(JSONString(s)) =>
        s
      case other =>
        fail(s"${key} is ${other}")

  test("create a table, then append to it") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    Parquet.writeDataset(root, second, append)
    read(root) shouldBe first ++ second
    read(root, ParquetDatasetOptions.default.withVersion(0)) shouldBe first
    kinds(logActions(root, 0)) shouldBe
      Seq("commitInfo", "protocol", "metaData", "add", "add", "add")
    kinds(logActions(root, 1)) shouldBe Seq("commitInfo", "add")
    // A null partition value is JSON null
    addsOf(logActions(root, 0)).exists(a =>
      a.get("partitionValues").contains(JSONObject(Seq("country" -> JSONNull())))
    ) shouldBe true
  }

  test("an append creates the table when the folder is empty") {
    val root = newRoot()
    Parquet.writeDataset(root, first, append)
    read(root) shouldBe first
  }

  test("record the protocol, schema, and stats of a new table") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    val as       = logActions(root, 0)
    val protocol = as.flatMap(_.get("protocol")).head.asInstanceOf[JSONObject]
    protocol.get("minReaderVersion") shouldBe Some(JSONLong(1))
    protocol.get("minWriterVersion") shouldBe Some(JSONLong(2))
    val meta   = as.flatMap(_.get("metaData")).head.asInstanceOf[JSONObject]
    val schema = JSON.parse(str(meta, "schemaString")).asInstanceOf[JSONObject]
    DeltaLog.fields(schema).map((n, t, nullable) => (n, t, nullable)) shouldBe
      IndexedSeq(
        ("id", JSONString("long"), false),
        ("item", JSONString("string"), false),
        ("country", JSONString("string"), true)
      )
    meta.get("partitionColumns") shouldBe Some(JSONArray(IndexedSeq(JSONString("country"))))
    val jp    = addsOf(as).find(a => str(a, "path").startsWith("country=JP/")).get
    val stats = JSON.parse(str(jp, "stats")).asInstanceOf[JSONObject]
    stats.get("numRecords") shouldBe Some(JSONLong(1))
    stats.get("minValues").map(_.toJSON) shouldBe Some("""{"id":1,"item":"apple"}""")
    stats.get("nullCount").map(_.toJSON) shouldBe Some("""{"id":0,"item":0}""")
  }

  test("round timestamp bounds outward to milliseconds") {
    val root = newRoot()
    val t1   = Instant.parse("2026-11-20T01:02:03.456789Z")
    val rows = Seq(DwDated(1, LocalDate.of(2026, 11, 20), t1))
    Parquet.writeDataset(
      root,
      rows,
      ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Delta)
    )
    val stats = JSON.parse(str(addsOf(logActions(root, 0)).head, "stats")).asInstanceOf[JSONObject]
    stats.get("minValues").map(_.toJSON) shouldBe
      Some("""{"id":1,"dt":"2026-11-20","at":"2026-11-20T01:02:03.456Z"}""")
    stats.get("maxValues").map(_.toJSON) shouldBe
      Some("""{"id":1,"dt":"2026-11-20","at":"2026-11-20T01:02:03.457Z"}""")
  }

  test("overwrite removes the live files, which time travel still reads") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    Parquet.writeDataset(root, second, asDelta.withMode(ParquetWriteMode.Overwrite))
    read(root) shouldBe second
    read(root, ParquetDatasetOptions.default.withVersion(0)) shouldBe first
    kinds(logActions(root, 1)).count(_ == "remove") shouldBe 3
  }

  test("overwrite partitions replaces only the partitions written") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    Parquet.writeDataset(root, second, asDelta.withMode(ParquetWriteMode.OverwritePartitions))
    read(root) shouldBe Seq(first(1), first(2), second(0))
  }

  test("encode partition folders in action paths") {
    val root  = newRoot()
    val value = "a:b %c é"
    val rows  = Seq(DwSale(1, "x", Some(value)))
    Parquet.writeDataset(root, rows, asDelta)
    read(root) shouldBe rows
    val path = str(addsOf(logActions(root, 0)).head, "path")
    path.startsWith("country=a%253Ab%20%2525c%20%C3%A9/") shouldBe true
  }

  test("refuse a write that doesn't fit the table") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    intercept[ParquetException] {
      Parquet.writeDataset(root, first, asDelta)
    }.getMessage shouldContain "is already a Delta table (version 0)"
    intercept[ParquetException] {
      Parquet.writeDataset(
        root,
        Seq(DwOther(9, "x")),
        ParquetDatasetWriteOptions
          .default
          .withTableFormat(ParquetTableFormat.Delta)
          .withMode(ParquetWriteMode.Append)
      )
    }.getMessage shouldContain "column item is missing"
    intercept[ParquetException] {
      Parquet.writeDataset(root, first, append.withPartitionBy("item"))
    }.getMessage shouldContain "is partitioned by (country)"
    intercept[ParquetException] {
      Parquet.writeDataset(root, first, append.withTableProperties(Map("owner" -> "me")))
    }.getMessage shouldContain "sets the properties of a new Delta table"
  }

  test("refuse a new log over plain Parquet files") {
    val root = newRoot()
    Parquet.writeDataset(root, first, ParquetDatasetWriteOptions.default.withPartitionBy("country"))
    intercept[ParquetException] {
      Parquet.writeDataset(root, first, append)
    }.getMessage shouldContain "and no Delta table"
  }

  test("write to a table found by Auto") {
    val root = newRoot()
    Parquet.writeDataset(root, first, asDelta)
    Parquet.writeDataset(
      root,
      second,
      ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
    )
    read(root) shouldBe first ++ second
  }

  test("create an append-only table") {
    val root = newRoot()
    Parquet.writeDataset(
      root,
      first,
      asDelta.withTableProperties(Map("delta.appendOnly" -> "TRUE"))
    )
    Parquet.writeDataset(root, second, append)
    intercept[ParquetException] {
      Parquet.writeDataset(root, second, asDelta.withMode(ParquetWriteMode.Overwrite))
    }.getMessage shouldContain "append-only"
    intercept[ParquetException] {
      Parquet.writeDataset(
        newRoot(),
        first,
        asDelta.withTableProperties(Map("delta.enableDeletionVectors" -> "true"))
      )
    }.getMessage shouldContain "can't set delta.enableDeletionVectors"
  }

  // ---- Protocols of tables other engines wrote ----

  private val schemaString =
    """{"type":"struct","fields":[{"name":"id","type":"long","nullable":false,"metadata":{}},{"name":"item","type":"string","nullable":false,"metadata":{}},{"name":"country","type":"string","nullable":true,"metadata":{}}]}"""

  /** A table whose version 0 has the given protocol and no files */
  private def tableWith(protocol: String): String =
    val root = newRoot()
    val meta = JSONObject(
      Seq(
        "metaData" ->
          JSONObject(
            Seq(
              "id"               -> JSONString("t"),
              "format"           -> JSONObject(Seq("provider" -> JSONString("parquet"))),
              "schemaString"     -> JSONString(schemaString),
              "partitionColumns" -> JSONArray(IndexedSeq(JSONString("country"))),
              "configuration"    -> JSONObject(Seq.empty)
            )
          )
      )
    )
    val log = IOPath.parse(s"${root}/_delta_log")
    FileSystem.createDirectory(log)
    FileSystem.writeBytes(
      IOPath.parse(logFile(root, 0)),
      s"""{"protocol":${protocol}}\n${meta.toJSON}\n""".getBytes(StandardCharsets.UTF_8)
    )
    root

  test("refuse tables with features Uni doesn't write") {
    val cases = Seq(
      """{"minReaderVersion":1,"minWriterVersion":4}""" ->
        "checkConstraints, generatedColumns, changeDataFeed",
      """{"minReaderVersion":2,"minWriterVersion":5}""" -> "columnMapping",
      """{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":[],"writerFeatures":["catalogManaged"]}""" ->
        "catalogManaged",
      """{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":[],"writerFeatures":["icebergCompatV2","columnMapping"]}""" ->
        "icebergCompatV2, columnMapping"
    )
    cases.foreach { (protocol, named) =>
      intercept[ParquetException] {
        Parquet.writeDataset(tableWith(protocol), first, append)
      }.getMessage shouldContain s"uses Delta features that Uni doesn't write: ${named}"
    }
  }

  test("append to and overwrite a table with deletion vectors") {
    val protocol =
      """{"minReaderVersion":3,"minWriterVersion":7,"readerFeatures":["deletionVectors"],"writerFeatures":["deletionVectors","appendOnly","invariants"]}"""
    val root = tableWith(protocol)
    Parquet.writeDataset(root, first, append)
    kinds(logActions(root, 1)) shouldBe Seq("commitInfo", "add", "add", "add")
    Parquet.writeDataset(root, second, append.withMode(ParquetWriteMode.Overwrite))
    kinds(logActions(root, 2)) shouldBe Seq("commitInfo", "remove", "remove", "remove", "add")
  }

  // ---- Object stores ----

  private val bucketRoot = "s3://lake/sales"

  private def readAsync(store: MemoryObjectStore): Rx[Seq[DwSale]] = Parquet
    .datasetAsync(store, bucketRoot)
    .flatMap(_.readAllAsync[DwSale]())
    .map(_.sortBy(_.id))

  private def logKeys(store: MemoryObjectStore): Seq[String] =
    store.keys(s"${bucketRoot}/_delta_log/").map(_.stripPrefix(s"${bucketRoot}/_delta_log/")).sorted

  /** A blind append by another writer, as version `v`: one file of `jp` rows */
  private def otherAppend(store: MemoryObjectStore, v: Long, country: String): Unit =
    val add = JSONObject(
      Seq(
        "add" ->
          JSONObject(
            Seq(
              "path"             -> JSONString(s"country=${country}/other.parquet"),
              "partitionValues"  -> JSONObject(Seq("country" -> JSONString(country))),
              "size"             -> JSONLong(1),
              "modificationTime" -> JSONLong(0),
              "dataChange"       -> JSONBoolean(true)
            )
          )
      )
    )
    store.putObject(
      s"${bucketRoot}/_delta_log/${DeltaWrite.commitName(v)}",
      s"${add.toJSON}\n".getBytes(StandardCharsets.UTF_8)
    )

  test("create and append asynchronously in an object store") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, first, asDelta)
      .flatMap(_ => Parquet.writeDatasetAsync(store, bucketRoot, second, append))
      .flatMap(_ => readAsync(store))
      .map { rows =>
        rows shouldBe first ++ second
        logKeys(store) shouldBe Seq(DeltaWrite.commitName(0), DeltaWrite.commitName(1))
      }
  }

  test("an append that lost the race retries after the other commit") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, first, asDelta)
      .flatMap { _ =>
        store.beforeCreate =
          uri =>
            if uri.toString.endsWith(DeltaWrite.commitName(1)) &&
              store.getObject(uri.toString).isEmpty
            then
              otherAppend(store, 1, "KR")
        Parquet.writeDatasetAsync(store, bucketRoot, second, append)
      }
      .map { _ =>
        store.beforeCreate = _ => ()
        logKeys(store) shouldBe (0 to 2).map(v => DeltaWrite.commitName(v))
        val v2 = actions(
          store.getObject(s"${bucketRoot}/_delta_log/${DeltaWrite.commitName(2)}").get
        )
        addsOf(v2).size shouldBe 1
      }
  }

  test("an overwrite fails when another writer added files, and deletes its own") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, first, asDelta)
      .flatMap { _ =>
        val before = store.keys(s"${bucketRoot}/").toSet
        store.beforeCreate =
          uri =>
            if uri.toString.endsWith(DeltaWrite.commitName(1)) &&
              store.getObject(uri.toString).isEmpty
            then
              otherAppend(store, 1, "KR")
        Parquet
          .writeDatasetAsync(
            store,
            bucketRoot,
            second,
            asDelta.withMode(ParquetWriteMode.Overwrite)
          )
          .map(_ => fail("the commit should fail"))
          .recover { case e: ParquetException =>
            store.beforeCreate = _ => ()
            e.getMessage shouldContain "which this overwrite would drop"
            store.keys(s"${bucketRoot}/").toSet -- before shouldBe
              Set(s"${bucketRoot}/_delta_log/${DeltaWrite.commitName(1)}")
          }
      }
  }

  test("an overwrite of other partitions doesn't conflict") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, first, asDelta)
      .flatMap { _ =>
        store.beforeCreate =
          uri =>
            if uri.toString.endsWith(DeltaWrite.commitName(1)) &&
              store.getObject(uri.toString).isEmpty
            then
              otherAppend(store, 1, "KR")
        Parquet.writeDatasetAsync(
          store,
          bucketRoot,
          second,
          asDelta.withMode(ParquetWriteMode.OverwritePartitions)
        )
      }
      .map { _ =>
        store.beforeCreate = _ => ()
        logKeys(store).last shouldBe DeltaWrite.commitName(2)
      }
  }

  test("refuse an S3 endpoint that hasn't opted in to conditional writes") {
    val store = ObjectStore.s3(
      S3Config().withEndpoint("http://127.0.0.1:9").withPathStyle(true).noCredentials
    )
    try
      for s <- Seq(store, ObjectStore.cached(store), ObjectStore.cached(ObjectStore.cached(store)))
      do
        intercept[ParquetException] {
          Parquet.writeDataset(s, "s3://lake/sales", first, asDelta)
        }.getMessage shouldContain "S3Config.withConditionalWrites(true)"
    finally store.close()
  }

end DeltaWriteTest
