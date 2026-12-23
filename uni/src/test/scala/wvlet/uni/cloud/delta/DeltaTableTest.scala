package wvlet.uni.cloud.delta

import wvlet.uni.cloud.{CloudErrorCode, CloudException}
import wvlet.uni.cloud.parquet.*

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.rx.Rx
import wvlet.uni.cloud.storage.{ObjectInfo, ObjectUri}
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.nio.charset.StandardCharsets
import java.time.{Instant, LocalDate}

case class DeltaEvent(id: Long, name: String, dt: Option[LocalDate], country: String) derives Weaver

case class DeltaPoint(id: Int, v: Double) derives Weaver

case class DeltaIdName(id: Long, name: String) derives Weaver

case class DeltaAdded(id: Int, v: Double, added: String) derives Weaver

// The columns of a Delta checkpoint that the reader uses, for generated checkpoints
case class CpAdd(path: String, partitionValues: Map[String, String], size: Long) derives Weaver
case class CpProtocol(minReaderVersion: Int, minWriterVersion: Int) derives Weaver
case class CpMetaData(id: String, schemaString: String, partitionColumns: Seq[String])
    derives Weaver

case class CpRow(add: Option[CpAdd], protocol: Option[CpProtocol], metaData: Option[CpMetaData])
    derives Weaver

/**
  * Reads Delta Lake tables. `partitioned`, `checkpoint`, and `empty` under
  * `src/test/resources/parquet/delta` were written by delta-rs (`make_delta.py` there); other cases
  * write their logs by hand.
  */
class DeltaTableTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def fixture(name: String): String = TestFiles.path(s"delta/${name}").path

  /** The files of a fixture table, as relative paths and bytes */
  private def fixtureFiles(name: String): Seq[(String, Array[Byte])] = ParquetDataset
    .listLocal(TestFiles.path(s"delta/${name}"))
    .map(l => l.segments.mkString("/") -> FileSystem.readBytes(IOPath.parse(l.path)))

  /** A new temp directory with the given files */
  private def tableDir(files: (String, Array[Byte])*): IOPath =
    val root = FileSystem.createTempDirectory("uni-parquet-delta")
    dirs = root :: dirs
    files.foreach { (rel, bytes) =>
      val path = root.resolve(rel)
      mkdirs(path.parent.get)
      FileSystem.writeBytes(path, bytes)
    }
    root

  private def mkdirs(p: IOPath): Unit =
    if !FileSystem.exists(p) then
      p.parent.foreach(mkdirs)
      FileSystem.createDirectory(p)

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def commit(v: Long): String = f"_delta_log/${v}%020d.json"

  private def events(ds: ParquetDataset): Seq[DeltaEvent] =
    try ds.readAs[DeltaEvent]().toSeq.sortBy(_.id)
    finally ds.close()

  private val pointSchema =
    """{"type":"struct","fields":[{"name":"id","type":"integer","nullable":true,"metadata":{}},{"name":"v","type":"double","nullable":true,"metadata":{}}]}"""

  private def protocolLine(reader: Int, features: Seq[String] = Nil): String =
    val f =
      if features.isEmpty then
        ""
      else
        s""","readerFeatures":[${features.map(x => s"\"${x}\"").mkString(",")}]"""
    s"""{"protocol":{"minReaderVersion":${reader},"minWriterVersion":7${f}}}"""

  private def metaLine(schema: String, partitions: Seq[String] = Nil): String =
    val json = JSONString(schema).toJSON
    s"""{"metaData":{"id":"t","format":{"provider":"parquet","options":{}},"schemaString":${json},"partitionColumns":[${partitions
        .map(p => s"\"${p}\"")
        .mkString(",")}],"configuration":{}}}"""

  private def addLine(
      path: String,
      size: Long,
      partitions: String = "{}",
      stats: String = ""
  ): String =
    val st =
      if stats.isEmpty then
        ""
      else
        s""","stats":${JSONString(stats).toJSON}"""
    s"""{"add":{"path":"${path}","partitionValues":${partitions},"size":${size},"modificationTime":0,"dataChange":true${st}}}"""

  private def points(ids: Int*): Array[Byte] = Parquet.writeBytes(
    ids.map(i => DeltaPoint(i, i * 1.5))
  )

  test("read the live files of the latest version") {
    val ds = Parquet.dataset(fixture("partitioned"))
    ds.partitionColumns.map(_.name) shouldBe IndexedSeq("dt", "country")
    // The rewrite for `DELETE WHERE id = 2` replaced a file, which is still on disk
    ds.files.size shouldBe 3
    events(ds) shouldBe
      Seq(
        DeltaEvent(1, "n1", Some(LocalDate.of(2026, 11, 19)), "JP"),
        DeltaEvent(3, "n3", Some(LocalDate.of(2026, 11, 19)), "JP"),
        DeltaEvent(4, "n4", Some(LocalDate.of(2026, 11, 20)), "US"),
        DeltaEvent(5, "n5", Some(LocalDate.of(2026, 11, 20)), "US"),
        DeltaEvent(6, "n6", None, "JP")
      )
  }

  test("read the raw files with withTableFormat(Files)") {
    val ds = Parquet.dataset(
      fixture("partitioned"),
      ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Files)
    )
    // The removed file is read too, so ids 1 and 3 show up twice
    try ds.readRows().map(_("id")).toSeq shouldBeInAnyOrder Seq(1L, 1L, 2L, 3L, 3L, 4L, 5L, 6L)
    finally ds.close()
  }

  test("refuse a partition folder below a table root") {
    val table = fixture("partitioned")
    val files = ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Files)
    // The folder also holds the file that `DELETE WHERE id = 2` removed
    Seq("dt=2026-11-19", "dt=2026-11-19/country=JP/").foreach { folder =>
      val message = intercept[ParquetException](Parquet.dataset(s"${table}/${folder}")).getMessage
      message shouldMatch {
        case s"${_} is a partition folder of the Delta table ${t}/partitioned/, ${_}" =>
      }
      val ds = Parquet.dataset(s"${table}/${folder}", files)
      try ds.readRows().map(_("id")).toSeq shouldBeInAnyOrder Seq(1L, 1L, 2L, 3L, 3L)
      finally ds.close()
    }
    // A table whose own folder looks like a partition
    val regional = tableDir(fixtureFiles("partitioned").map((p, b) => s"region=us/${p}" -> b)*)
    intercept[ParquetException] {
      Parquet.dataset(regional.resolve("region=us/dt=2026-11-19").path)
    }.getMessage shouldContain "/region=us/, whose log"
    // One file, and partition folders of no table
    val file = Parquet.dataset(Parquet.dataset(table).files.head.path)
    try file.files.size shouldBe 1
    finally file.close()
    val plain = Parquet.dataset(tableDir("dt=1/a.parquet" -> points(1)).resolve("dt=1").path)
    try plain.readRows().map(_("id")).toSeq shouldBe Seq(1)
    finally plain.close()
  }

  test("prune files by partition values") {
    val ds = Parquet.dataset(fixture("partitioned"))
    try
      val opts = ParquetReadOptions.default.withFilter(col("country") === "US")
      ds.selectFiles(opts).size shouldBe 1
      ds.readRows(opts).map(_("id")).toSeq shouldBeInAnyOrder Seq(4L, 5L)
    finally
      ds.close()
  }

  test("skip files by the statistics in the log") {
    val ds                                           = Parquet.dataset(fixture("partitioned"))
    def selected(f: ParquetFilter): Seq[DatasetFile] = ds.selectFiles(
      ParquetReadOptions.default.withFilter(f)
    )
    try
      ds.files.size shouldBe 3
      // Files of ids 1-3, 4-5, and 6
      selected(col("id") === 4L).size shouldBe 1
      selected(col("id") >= 3L).size shouldBe 3
      selected(col("id") > 100L).size shouldBe 0
      selected(col("name") === "n6").size shouldBe 1
      selected(col("name").isNull).size shouldBe 0
      selected(col("country") === "US" && col("id") === 6L).size shouldBe 0
      ds.readRows(ParquetReadOptions.default.withFilter(col("id") >= 5L))
        .map(_("id"))
        .toSeq shouldBeInAnyOrder Seq(5L, 6L)
    finally
      ds.close()
    // From a checkpoint too
    val cp = Parquet.dataset(fixture("checkpoint"), ParquetDatasetOptions.default.withVersion(3))
    try
      cp.files.size shouldBe 4
      cp.selectFiles(ParquetReadOptions.default.withFilter(col("id") === 1)).size shouldBe 1
    finally
      cp.close()
  }

  test("statistics that are missing, cut, or unclear don't skip a file") {
    val schema =
      """{"type":"struct","fields":[{"name":"id","type":"long","nullable":true,"metadata":{}},{"name":"s","type":"string","nullable":true,"metadata":{}},{"name":"t","type":"timestamp","nullable":true,"metadata":{}},{"name":"d","type":"date","nullable":true,"metadata":{}},{"name":"x","type":"double","nullable":true,"metadata":{}}]}"""
    def mayRead(stats: String, f: ParquetFilter): Boolean =
      val dir = tableDir(
        commit(0) ->
          utf8(
            Seq(protocolLine(1), metaLine(schema), addLine("a.parquet", 1L, stats = stats))
              .mkString("\n")
          )
      )
      val ds = Parquet.dataset(dir.path)
      try ds.selectFiles(ParquetReadOptions.default.withFilter(f)).nonEmpty
      finally ds.close()
    def range(column: String, min: String, max: String): String =
      s"""{"numRecords":3,"minValues":{"${column}":${min}},"maxValues":{"${column}":${max}},"nullCount":{"${column}":0}}"""

    mayRead(range("id", "1", "3"), col("id") === 4L) shouldBe false
    Seq(
      "",
      "not JSON",
      "[]",
      "{}",
      """{"numRecords":3}""",
      """{"numRecords":3,"minValues":{"id":5}}""",
      """{"minValues":{"id":1},"maxValues":{"id":3}}""",
      range("id", "\"1\"", "\"3\""),
      range("id", "1.5", "3.5"),
      range("id", "null", "null")
    ).foreach(st => mayRead(st, col("id") === 4L) shouldBe true)

    // Spark cuts strings to 32 characters. Its max gets U+FFFD, which sorts below an emoji, and
    // other writers may add nothing
    val cut = "a" * 32
    Seq(s"${cut}\uFFFD", cut).foreach { max =>
      val st = range("s", s"\"${cut}\"", s"\"${max}\"")
      mayRead(st, col("s") === s"${cut}\uD83D\uDE00") shouldBe true
      mayRead(st, col("s") === s"${cut}b") shouldBe true
      mayRead(st, col("s") === "ab") shouldBe false
    }
    mayRead(range("s", "\"a\"", "\"b\""), col("s") === "bb") shouldBe false

    // A max cut to milliseconds, and a time zone other than UTC
    val t     = Instant.parse("2026-12-23T01:02:03.004567Z")
    val times = Seq(
      "2026-12-23T01:02:03.004Z",
      "2026-12-23T10:02:03.004+09:00",
      "2026-12-22T21:32:03.004-03:30",
      "2026-12-23 01:02:03.004Z"
    )
    times.foreach { s =>
      val st = range("t", s"\"${s}\"", s"\"${s}\"")
      mayRead(st, col("t") === t) shouldBe true
      mayRead(st, col("t") > t.plusMillis(1)) shouldBe false
      mayRead(st, col("t") < t.minusMillis(1)) shouldBe false
    }
    val early = Instant.parse("1969-12-31T23:59:58.5Z")
    val old   = range("t", "\"1969-12-31T23:59:58.5Z\"", "\"1969-12-31T23:59:58.5Z\"")
    mayRead(old, col("t") === early) shouldBe true
    mayRead(old, col("t") > early.plusMillis(1)) shouldBe false
    mayRead(old, col("t") < early) shouldBe false
    for bad <- Seq("2026-02-30T01:02:03Z", "2026-12-23T24:00:00Z", "2026-12-23T01:02:03+19:00") do
      mayRead(range("t", s"\"${bad}\"", s"\"${bad}\""), col("t") === early) shouldBe true
    // Without a zone, the text doesn't tell the instant
    val local = range("t", "\"2026-12-23T01:02:03.004\"", "\"2026-12-23T01:02:03.004\"")
    mayRead(local, col("t") > t.plusMillis(1)) shouldBe true
    val dates = range("d", "\"2026-12-01\"", "\"2026-12-05\"")
    mayRead(dates, col("d") === LocalDate.of(2026, 12, 5)) shouldBe true
    mayRead(dates, col("d") === LocalDate.of(2026, 12, 6)) shouldBe false
    // A float's max may leave out NaN
    mayRead(range("x", "1.0", "2.0"), col("x") > 5.0) shouldBe true
    // A value of another column that doesn't parse
    mayRead(
      """{"numRecords":3,"minValues":{"id":1,"d":"x"},"maxValues":{"id":3,"d":"x"}}""",
      col("id") === 4L
    ) shouldBe false
    // Every value is null
    val nulls = """{"numRecords":3,"nullCount":{"id":3,"x":3}}"""
    mayRead(nulls, col("id") === 1L) shouldBe false
    mayRead(nulls, col("x") > 5.0) shouldBe false
    mayRead(nulls, col("id").isNull) shouldBe true
  }

  test("a read keeps the table's columns when it skips the files that have them") {
    val schema =
      """{"type":"struct","fields":[{"name":"id","type":"integer","nullable":true,"metadata":{}},{"name":"V","type":"double","nullable":true,"metadata":{}},{"name":"added","type":"string","nullable":true,"metadata":{}}]}"""
    val a   = points(1)
    val b   = Parquet.writeBytes(Seq(DeltaAdded(2, 3.0, "x")))
    val dir = tableDir(
      "a.parquet" -> a,
      "b.parquet" -> b,
      commit(0)   ->
        utf8(
          Seq(
            protocolLine(1),
            metaLine(schema),
            addLine("a.parquet", a.length, stats = idStats(1)),
            addLine("b.parquet", b.length, stats = idStats(2))
          ).mkString("\n")
        )
    )
    val ds = Parquet.dataset(dir.path)
    try
      // The files name the table's V in another case
      def rows(id: Int) = ds.readRows(ParquetReadOptions.default.withFilter(col("id") === id)).toSeq
      rows(1) shouldBe Seq(Map("id" -> 1, "V" -> 1.5, "added" -> null))
      rows(2) shouldBe Seq(Map("id" -> 2, "V" -> 3.0, "added" -> "x"))
      rows(3) shouldBe Seq.empty
    finally
      ds.close()
  }

  private def idStats(id: Int): String =
    s"""{"numRecords":1,"minValues":{"id":${id}},"maxValues":{"id":${id}},"nullCount":{"id":0}}"""

  test("read tables with column mapping by name and by ID") {
    // Rows that Spark reads, after columns, struct fields, and the partition column were renamed,
    // dropped, and added again under old names
    val expected = expectedRows("mapped_expected.jsonl")
    Seq("mapped_name", "mapped_id").foreach { name =>
      val ds = Parquet.dataset(fixture(name))
      try
        ds.schema.fields.map(_.name) shouldBe
          IndexedSeq("id", "name", "s", "items", "attrs", "gone", "old", "part")
        ds.declaredSchema.get.fields.map(_.name) shouldBe ds.schema.fields.map(_.name)
        ds.readJson().map(withoutNulls).toSeq shouldBeInAnyOrder expected
        // Statistics and partition values are under physical names
        def files(f: ParquetFilter) = ds.selectFiles(ParquetReadOptions.default.withFilter(f)).size
        files(col("name") === "c") shouldBe 1
        files(col("name") === "z") shouldBe 0
        files(col("part") === "p1") shouldBe 1
        // A file from before the column was added says nothing about it
        files(col("old") === 30) shouldBe 2
        ds.readRows(ParquetReadOptions.default.withFilter(col("old") === 30).withColumns("id"))
          .toSeq shouldBe Seq(Map("id" -> 3L))
        ds.files.exists(ds.readsAsPlainFile) shouldBe false
      finally
        ds.close()
      // The names of an older version
      val v1 = Parquet.dataset(fixture(name), ParquetDatasetOptions.default.withVersion(1))
      try
        v1.schema.fields.map(_.name) shouldBe
          IndexedSeq("id", "old", "gone", "s", "items", "attrs", "p")
        v1.readRows().map(r => (r("old"), r("gone"))).toSeq shouldBe Seq("a" -> 10, "b" -> 20)
      finally
        v1.close()
    }
  }

  test("a column type that Uni can't write doesn't stop reads of a table") {
    val a      = points(1)
    val schema = pointSchema.replace(
      "\"fields\":[",
      """"fields":[{"name":"m","type":{"type":"map","keyType":{"type":"struct","fields":[{"name":"k","type":"integer","nullable":true,"metadata":{}}]},"valueType":"string","valueContainsNull":true},"nullable":true,"metadata":{}},"""
    )
    val dir = tableDir(
      "a.parquet" -> a,
      commit(0)   ->
        utf8(Seq(protocolLine(1), metaLine(schema), addLine("a.parquet", a.length)).mkString("\n"))
    )
    val ds = Parquet.dataset(dir.path)
    try
      ds.readRows(ParquetReadOptions.default.withColumns("id", "v")).toSeq shouldBe
        Seq(Map("id" -> 1, "v" -> 1.5))
      ds.declaredSchema shouldBe None
    finally
      ds.close()
  }

  test("physical names match a file that has them in another case") {
    val a      = points(1)
    val schema = pointSchema.replace(
      """{"name":"id","type":"integer","nullable":true,"metadata":{}}""",
      """{"name":"key","type":"integer","nullable":true,"metadata":{"delta.columnMapping.id":1,"delta.columnMapping.physicalName":"ID"}}"""
    )
    schema shouldContain "physicalName"
    val meta = metaLine(schema).replace(
      "\"configuration\":{}",
      "\"configuration\":{\"delta.columnMapping.mode\":\"name\"}"
    )
    val dir = tableDir(
      "a.parquet" -> a,
      commit(0)   -> utf8(Seq(protocolLine(2), meta, addLine("a.parquet", a.length)).mkString("\n"))
    )
    val ds = Parquet.dataset(dir.path)
    try ds.readRows().toSeq shouldBe Seq(Map("key" -> 1, "v" -> 1.5))
    finally ds.close()
  }

  test("read v2 checkpoints with sidecar files") {
    val expected = expectedRows("v2_expected.jsonl")
    Seq("v2_json", "v2_parquet").foreach { name =>
      val ds = Parquet.dataset(fixture(name))
      try ds.readJson().map(withoutNulls).toSeq shouldBeInAnyOrder expected
      finally ds.close()
      // Version 5 is the checkpoint alone: its adds and tombstones are in two sidecars
      val v5 = Parquet.dataset(fixture(name), ParquetDatasetOptions.default.withVersion(5))
      try v5.readRows().map(_("id")).toSeq shouldBeInAnyOrder Seq(0L, 2L, 3L)
      finally v5.close()
      intercept[ParquetException] {
        Parquet.dataset(fixture(name), ParquetDatasetOptions.default.withVersion(4))
      }.getMessage shouldContain "The readable versions are 5 to 6"
    }
  }

  test("find the sidecars of a v2 checkpoint whatever its name, and beside other checkpoints") {
    def idsOf(files: Seq[(String, Array[Byte])]): Seq[Any] =
      val ds = Parquet.dataset(tableDir(files*).path)
      try ds.readRows().map(_("id")).toSeq
      finally ds.close()
    val live    = Seq(0L, 2L, 3L, 4L)
    val classic = "_delta_log/00000000000000000005.checkpoint.parquet"
    val part    = "_delta_log/00000000000000000005.checkpoint.0000000001.0000000002.parquet"
    // A classic name may hold v2 content too
    idsOf(
      fixtureFiles("v2_parquet").map((p, b) =>
        (
          if p.contains(".checkpoint.") && !p.contains("_sidecars") then
            classic
          else
            p
        ) -> b
      )
    ) shouldBeInAnyOrder live
    // An incomplete multi-part checkpoint doesn't count
    idsOf(fixtureFiles("v2_json") :+ (part -> utf8("x"))) shouldBeInAnyOrder live
    // Sidecar paths are URI-encoded
    idsOf(
      fixtureFiles("v2_json").map { (p, b) =>
        if p.contains("_sidecars") then
          p.replace("_sidecars/", "_sidecars/a b") -> b
        else
          p ->
            utf8OrBytes(p, b)(
              _.replace("{\"sidecar\":{\"path\":\"", "{\"sidecar\":{\"path\":\"a%20b")
            )
      }
    ) shouldBeInAnyOrder live
  }

  test("a damaged or misleading v2 checkpoint fails and names the file") {
    def failure(edit: String => String): String =
      val files = fixtureFiles("v2_json").map { (p, b) =>
        p -> (
          if p.contains(".checkpoint.") then
            utf8OrBytes(p, b)(edit)
          else
            b
        )
      }
      intercept[ParquetException](Parquet.dataset(tableDir(files*).path)).getMessage
    failure(s => s.substring(0, s.length / 2)) shouldContain "Can't read the Delta checkpoint"
    failure(_.replace("{\"path\":\"", "{\"path\":\"..%2F")) shouldContain "refers to the sidecar"
  }

  test("read a v2 checkpoint in an object store asynchronously") {
    storeWith("v2_json").flatMap { store =>
      Parquet
        .datasetAsync(store, bucketRoot)
        .flatMap(_.readAllRowsAsync())
        .map(_.map(_("id")) shouldBeInAnyOrder Seq(0L, 2L, 3L, 4L))
    }
  }

  test("a write to a table with a v2 checkpoint fails and names it") {
    // Also when the protocol no longer has the feature, whose old checkpoint may remain
    val root =
      tableDir(
        fixtureFiles("v2_json").map { (p, bytes) =>
          p -> utf8OrBytes(p, bytes)(_.replace("v2Checkpoint", "vacuumProtocolCheck"))
        }*
      ).path
    Seq(root, tableDir(fixtureFiles("v2_parquet")*).path).foreach { r =>
      intercept[ParquetException] {
        Parquet.writeDataset(
          r,
          Seq(DeltaIdName(9L, "n9")),
          ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
        )
      }.getMessage shouldContain "v2Checkpoint"
    }
  }

  private def utf8OrBytes(path: String, bytes: Array[Byte])(edit: String => String): Array[Byte] =
    if path.endsWith(".json") then
      utf8(edit(String(bytes, StandardCharsets.UTF_8)))
    else
      bytes

  /** The rows Spark reads, from a file of one JSON object per line */
  private def expectedRows(file: String): Seq[JSONValue] = String(
    FileSystem.readBytes(TestFiles.path(s"delta/${file}")),
    StandardCharsets.UTF_8
  ).trim.split("\n").toSeq.map(line => withoutNulls(JSON.parse(line)))

  test("column mapping by ID needs field IDs, and an unknown mode is refused") {
    val a                   = points(1)
    def table(mode: String) =
      tableDir(
        "a.parquet" -> a,
        commit(0)   ->
          utf8(
            Seq(
              protocolLine(2),
              metaLine(pointSchema).replace(
                "\"configuration\":{}",
                s""""configuration":{"delta.columnMapping.mode":"${mode}"}"""
              ),
              addLine("a.parquet", a.length)
            ).mkString("\n")
          )
      ).path
    val ds = Parquet.dataset(table("id"))
    try intercept[ParquetException](ds.readRows().toSeq).getMessage shouldContain "has no field IDs"
    finally ds.close()
    intercept[ParquetException](Parquet.dataset(table("other"))).getMessage shouldContain
      "columnMapping mode other"
  }

  private def withoutNulls(v: JSONValue): JSONValue =
    v match
      case o: JSONObject =>
        JSONObject(
          o.v
            .collect {
              case (k, x) if !x.isInstanceOf[JSONNull] =>
                k -> withoutNulls(x)
            }
            .sortBy(_._1)
        )
      case JSONArray(xs) =>
        JSONArray(xs.map(withoutNulls))
      case other =>
        other

  test("time travel with withVersion") {
    val v0 = Parquet.dataset(fixture("partitioned"), ParquetDatasetOptions.default.withVersion(0))
    events(v0).map(_.id) shouldBe Seq(1L, 2L, 3L)
    val v2 = Parquet.dataset(fixture("partitioned"), ParquetDatasetOptions.default.withVersion(2))
    events(v2).map(_.id) shouldBe Seq(1L, 2L, 3L, 4L, 5L, 6L)
    val e = intercept[ParquetException] {
      Parquet.dataset(fixture("partitioned"), ParquetDatasetOptions.default.withVersion(9))
    }
    e.getMessage shouldContain "the readable versions are 0 to 3"
  }

  test("replay commits after a checkpoint") {
    val ds = Parquet.dataset(fixture("checkpoint"))
    try ds.readAs[DeltaPoint]().toSeq shouldBe Seq(DeltaPoint(10, 0.0))
    finally ds.close()
    // Version 3: the checkpoint at version 2 and commit 3
    val v3 = Parquet.dataset(fixture("checkpoint"), ParquetDatasetOptions.default.withVersion(3))
    try v3.readAs[DeltaPoint]().toSeq.sortBy(_.id).map(_.id) shouldBe Seq(0, 1, 2, 3)
    finally v3.close()
  }

  test("read versions from a checkpoint after log cleanup removed older commits") {
    val files = fixtureFiles("checkpoint").filterNot((p, _) => p == commit(0) || p == commit(1))
    val root  = tableDir(files*).path
    val v3    = Parquet.dataset(root, ParquetDatasetOptions.default.withVersion(3))
    try v3.readAs[DeltaPoint]().toSeq.map(_.id).sorted shouldBe Seq(0, 1, 2, 3)
    finally v3.close()
    val e = intercept[ParquetException] {
      Parquet.dataset(root, ParquetDatasetOptions.default.withVersion(1))
    }
    e.getMessage shouldContain "readable versions are 2 to 4"
  }

  test("an empty table has the schema from the log") {
    val ds = Parquet.dataset(fixture("empty"))
    try
      ds.files shouldBe IndexedSeq.empty
      ds.schema.fields.map(_.name) shouldBe IndexedSeq("id", "tags", "attrs", "pt")
      ds.readRows().toSeq shouldBe Seq.empty
    finally
      ds.close()
  }

  test("use a complete multi-part checkpoint and skip an incomplete one") {
    val meta                         = CpRow(None, None, Some(CpMetaData("t", pointSchema, Nil)))
    val prot                         = CpRow(None, Some(CpProtocol(1, 2)), None)
    def add(name: String, size: Int) = CpRow(Some(CpAdd(name, Map.empty, size.toLong)), None, None)
    val a                            = points(1)
    val b                            = points(2)
    val c                            = points(3)
    val root                         =
      tableDir(
        "a.parquet" -> a,
        "b.parquet" -> b,
        "c.parquet" -> c,
        commit(0)   ->
          utf8(
            Seq(protocolLine(1), metaLine(pointSchema), addLine("a.parquet", a.length)).mkString(
              "\n"
            )
          ),
        commit(1) -> utf8(addLine("b.parquet", b.length)),
        commit(2) -> utf8(addLine("c.parquet", c.length)),
        // Version 1 in two parts
        f"_delta_log/${1}%020d.checkpoint.${1}%010d.${2}%010d.parquet" ->
          Parquet.writeBytes(Seq(meta, prot, add("a.parquet", a.length))),
        f"_delta_log/${1}%020d.checkpoint.${2}%010d.${2}%010d.parquet" ->
          Parquet.writeBytes(Seq(add("b.parquet", b.length))),
        // Version 2, with a part missing
        f"_delta_log/${2}%020d.checkpoint.${1}%010d.${2}%010d.parquet" ->
          Parquet.writeBytes(Seq(meta, prot))
      ).path
    val plan = DeltaLog.plan(s"${root}/", ParquetDataset.listLocal(IOPath.parse(root)), None)
    plan.checkpoint.size shouldBe 2
    plan.commits.map(_.segments.last) shouldBe Seq(f"${2}%020d.json")
    val ds = Parquet.dataset(root)
    try ds.readAs[DeltaPoint]().toSeq.map(_.id).sorted shouldBe Seq(1, 2, 3)
    finally ds.close()
  }

  test("refuse reader features that change what files mean") {
    val a                       = points(1)
    def table(protocol: String) =
      tableDir(
        "a.parquet" -> a,
        commit(0)   ->
          utf8(Seq(protocol, metaLine(pointSchema), addLine("a.parquet", a.length)).mkString("\n"))
      ).path
    val v2 = intercept[ParquetException] {
      Parquet.dataset(table(protocolLine(3, Seq("deletionVectors", "catalogManaged"))))
    }
    v2.getMessage shouldContain "doesn't support: catalogManaged"
    // Features that don't change reads are fine, and column mapping is off without its property
    Seq(protocolLine(2), protocolLine(3, Seq("timestampNtz", "deletionVectors", "columnMapping")))
      .foreach { protocol =>
        val ok = Parquet.dataset(table(protocol))
        try ok.readAs[DeltaPoint]().toSeq shouldBe Seq(DeltaPoint(1, 1.5))
        finally ok.close()
      }
  }

  test("the newest protocol at the target version decides") {
    val a    = points(1)
    val root =
      tableDir(
        "a.parquet" -> a,
        commit(0)   ->
          utf8(
            Seq(protocolLine(1), metaLine(pointSchema), addLine("a.parquet", a.length)).mkString(
              "\n"
            )
          ),
        commit(1) -> utf8(protocolLine(3, Seq("catalogManaged")))
      ).path
    intercept[ParquetException](Parquet.dataset(root))
    val v0 = Parquet.dataset(root, ParquetDatasetOptions.default.withVersion(0))
    try v0.readAs[DeltaPoint]().toSeq shouldBe Seq(DeltaPoint(1, 1.5))
    finally v0.close()
  }

  test("partition values: empty strings are null, absolute paths, and unsupported types") {
    val schema =
      """{"type":"struct","fields":[{"name":"id","type":"integer","nullable":true,"metadata":{}},{"name":"v","type":"double","nullable":true,"metadata":{}},{"name":"flag","type":"boolean","nullable":true,"metadata":{}},{"name":"n","type":"long","nullable":true,"metadata":{}}]}"""
    val a   = points(1)
    val b   = points(2)
    val dir = tableDir("x/a%20b.parquet" -> a, "b.parquet" -> b)
    // file:///C:/... on Windows, file:///tmp/... elsewhere
    val absB = s"file:///${dir.posixPath.stripPrefix("/")}/b.parquet"
    FileSystem.writeBytes(
      dir.resolve(commit(0)),
      utf8(
        Seq(
          protocolLine(1),
          metaLine(schema, Seq("flag", "n")),
          // %25 decodes to %, the file name on disk
          addLine("x/a%2520b.parquet", a.length, """{"flag":"true","n":""}"""),
          addLine(absB, b.length, """{"flag":"false","n":"7"}""")
        ).mkString("\n")
      )
    )
    val e = intercept[ParquetException](Parquet.dataset(dir.path))
    e.getMessage shouldContain "withPartitionType(\"flag\", ParquetType.STRING)"
    val ds = Parquet.dataset(
      dir.path,
      ParquetDatasetOptions.default.withPartitionType("flag", ParquetType.STRING)
    )
    try
      ds.files.map(_.path) shouldBe
        IndexedSeq(dir.resolve("b.parquet").path, dir.resolve("x/a%20b.parquet").path)
      ds.readRows().toSeq.map(r => (r("id"), r("flag"), r("n"))) shouldBeInAnyOrder
        Seq((1, "true", null), (2, "false", 7L))
    finally
      ds.close()
  }

  test("refuse data file paths with dot segments") {
    Seq("../a.parquet", "x/%2e%2e/%2E%2E/a.parquet", "./a.parquet", "x/..").foreach { path =>
      val dir = tableDir("a.parquet" -> points(1))
      FileSystem.writeBytes(
        dir.resolve(commit(0)),
        utf8(Seq(protocolLine(1), metaLine(pointSchema), addLine(path, 10)).mkString("\n"))
      )
      intercept[ParquetException](Parquet.dataset(dir.path)).getMessage shouldContain
        "'.' or '..' path segment"
    }
  }

  test("Delta-only options need a Delta root") {
    val plain = tableDir("a.parquet" -> points(1)).path
    intercept[ParquetException] {
      Parquet.dataset(
        plain,
        ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Delta)
      )
    }.getMessage shouldContain "is not a Delta table"
    intercept[IllegalArgumentException] {
      Parquet.dataset(plain, ParquetDatasetOptions.default.withVersion(0))
    }
    intercept[IllegalArgumentException] {
      Parquet.dataset(
        s"${fixture("partitioned")}/dt=*",
        ParquetDatasetOptions.default.withVersion(0)
      )
    }
  }

  private val bucketRoot = "s3://lake/events"

  private def storeWith(name: String): Rx[MemoryObjectStore] =
    val store = MemoryObjectStore()
    fixtureFiles(name)
      .foldLeft(Rx.single(())) { case (done, (p, bytes)) =>
        done.flatMap(_ => store.putAsync(ObjectUri.parse(s"${bucketRoot}/${p}"), bytes, ""))
      }
      .map(_ => store)

  test("read a Delta table in an object store asynchronously") {
    storeWith("partitioned").flatMap { store =>
      Parquet
        .datasetAsync(store, bucketRoot)
        .flatMap { ds =>
          ds.files.size shouldBe 3
          ds.files.head.path shouldMatch {
            case p: String if p.startsWith("s3://lake/events/dt=") =>
          }
          ds.readAllAsync[DeltaEvent]().map(_.map(_.id).sorted)
        }
        .map(_ shouldBe Seq(1L, 3L, 4L, 5L, 6L))
    }
  }

  test("refuse a partition folder below a table root in an object store") {
    storeWith("partitioned").flatMap { store =>
      Parquet
        .datasetAsync(store, s"${bucketRoot}/dt=2026-11-19")
        .transform { result =>
          result.failed.get.getMessage shouldContain
            s"is a partition folder of the Delta table ${bucketRoot}/"
        }
    }
  }

  test("read a partition folder when the log can't be listed") {
    val store =
      new MemoryObjectStore():
        override def listAsync(uri: ObjectUri, recursive: Boolean): Rx[Seq[ObjectInfo]] =
          if uri.key.contains("_delta_log") then
            Rx.exception(CloudException(CloudErrorCode.AccessDenied, "not allowed"))
          else
            super.listAsync(uri, recursive)
    store
      .putAsync(ObjectUri.parse(s"${bucketRoot}/dt=1/a.parquet"), points(1), "")
      .flatMap(_ => Parquet.datasetAsync(store, s"${bucketRoot}/dt=1"))
      .map { ds =>
        ds.files.size shouldBe 1
        ds.close()
      }
  }

  test("list only the log with withTableFormat(Delta)") {
    storeWith("checkpoint").flatMap { store =>
      Parquet
        .datasetAsync(
          store,
          bucketRoot,
          ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Delta).withVersion(3)
        )
        .flatMap(_.readAllAsync[DeltaPoint]())
        .map(_.map(_.id).sorted shouldBe Seq(0, 1, 2, 3))
    }
  }

end DeltaTableTest
