package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest

import java.time.Instant
import java.time.LocalDate

case class IcebergVisit(id: Long, at: Instant, user: String, day: Option[LocalDate], n: Int)
    derives wvlet.uni.weaver.Weaver

/** Writes Iceberg tables partitioned by time and truncate transforms */
class IcebergTransformWriteTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()
  import IcebergTransform.*

  private val start = Instant.parse("2026-11-20T22:30:00Z")

  // One visit every 30 minutes, across midnight
  private val visits = (0 until 8).map { i =>
    IcebergVisit(
      i.toLong,
      start.plusSeconds(1800L * i),
      s"user${i % 3}-${i}",
      Option.when(i != 5)(LocalDate.of(2026, 10 + i % 3, 1)),
      i * 4 - 10
    )
  }

  private val asIceberg = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  private val append = asIceberg.withMode(ParquetWriteMode.Append)

  private def by(column: String, t: IcebergTransform) = asIceberg.withPartitionTransform(column, t)

  private def read(root: String): Seq[IcebergVisit] =
    val ds = Parquet.dataset(root)
    try ds.readAs[IcebergVisit]().toSeq.sortBy(_.id)
    finally ds.close()

  /** Each live file's partition value, with the rows in the file */
  private def files(root: String): Seq[(Any, Seq[IcebergVisit])] =
    val target = DatasetTarget.Local(IOPath.parse(root))
    val layout = DatasetWriterCore.icebergLayout(target)
    val t      = DatasetWriterCore.runStepsSync(target, IcebergWrite.load(layout)).get
    val live   = DatasetWriterCore.runStepsSync(target, IcebergWrite.liveFiles(layout, t)).data
    val ds     = Parquet.dataset(root)
    try live.map { f =>
        val file = ds.files.filter(_.path == f.key)
        file.size shouldBe 1
        f.partition.asInstanceOf[Map[String, Any]].values.head ->
          ds.withFiles(file).readAs[IcebergVisit]().toSeq
      }
    finally ds.close()

  private def specFields(root: String): Seq[(String, String)] = metadata(root, newestVersion(root))
    .get("partition-specs")
    .collect { case JSONArray(specs) =>
      specs.last
    }
    .collect { case o: JSONObject =>
      o.get("fields")
        .collect { case JSONArray(fs) =>
          fs.collect { case f: JSONObject =>
            (f.get("name"), f.get("transform")) match
              case (Some(JSONString(n)), Some(JSONString(t))) =>
                n -> t
              case other =>
                fail(s"unexpected field ${other}")
          }
        }
    }
    .flatten
    .getOrElse(Seq.empty)

  private def date(v: IcebergVisit): LocalDate = LocalDate.ofEpochDay(v.at.getEpochSecond / 86400)

  private val cases: Seq[(String, IcebergTransform, String, IcebergVisit => Any)] = Seq(
    ("at", Year, "at_year", v => date(v).getYear - 1970),
    ("at", Month, "at_month", v => (date(v).getYear - 1970) * 12 + date(v).getMonthValue - 1),
    ("at", Day, "at_day", v => (v.at.getEpochSecond / 86400).toInt),
    ("at", Hour, "at_hour", v => (v.at.getEpochSecond / 3600).toInt),
    (
      "day",
      Month,
      "day_month",
      v => v.day.map(d => (d.getYear - 1970) * 12 + d.getMonthValue - 1).orNull
    ),
    ("user", Truncate(5), "user_trunc", _.user.take(5)),
    ("n", Truncate(10), "n_trunc", v => Math.floorDiv(v.n, 10) * 10),
    ("id", Truncate(4), "id_trunc", v => v.id / 4 * 4)
  )

  private def check(root: String, expected: Seq[IcebergVisit])(value: IcebergVisit => Any): Unit =
    read(root) shouldBe expected
    files(root).foreach { (p, rows) =>
      rows.nonEmpty shouldBe true
      rows.foreach(r => value(r) shouldBe p)
    }

  for (column, t, name, value) <- cases do
    test(s"write, append, update, delete, and compact by ${t.name}(${column})") {
      val root = newRoot()
      Parquet.writeDataset(root, visits.take(4), by(column, t))
      specFields(root) shouldBe Seq(name -> t.name)
      files(root).size shouldBe visits.take(4).map(value).distinct.size
      // Without options, the table's spec applies
      Parquet.writeDataset(root, visits.drop(4), append)
      check(root, visits)(value)

      // An update moves rows to their new partitions
      def change(v: IcebergVisit) = v.copy(
        at = v.at.plusSeconds(86400 * 40),
        user = s"new-${v.id}",
        day = Some(LocalDate.of(1969, 2, 3)),
        n = v.n - 100
      )
      Iceberg.updateRows[IcebergVisit](root, col("id") === 2L)(change) shouldBe 1L
      val updated = visits.map(v =>
        if v.id == 2 then
          change(v)
        else
          v
      )
      read(root) shouldBe updated
      Iceberg.deleteRows(root, col("id") === 3L) shouldBe 1L
      Iceberg.compactTable(root, IcebergCompactionOptions.default.withMinInputFiles(1))
      read(root) shouldBe updated.filter(_.id != 3)
      check(root, updated.filter(_.id != 3))(value)
    }

  end for

  test("name partition folders and values as iceberg-java does") {
    val written = Parquet.writeDataset(newRoot(), visits, by("at", Hour))
    written.head.partitions shouldBe Map("at_hour" -> (start.getEpochSecond / 3600).toInt)
    // Local paths use backslashes on Windows
    written.head.path.replace('\\', '/') shouldContain "/data/at_hour=2026-11-20-22/"
    val byDay = Parquet.writeDataset(newRoot(), visits, by("at", Day))
    byDay.head.path.replace('\\', '/') shouldContain "/data/at_day=2026-11-20/"
  }

  test("write column batches by day") {
    val source = Parquet.writeBytes(visits)
    val root   = newRoot()
    val in     = Parquet.open(source)
    val w      = Parquet.newDatasetBatchWriter(root, in.schema, by("at", Day))
    try
      w.writeAll(in.readBatches())
    finally
      w.close()
      in.close()
    check(root, visits)(v => (v.at.getEpochSecond / 86400).toInt)
  }

  test("partition timestamps in nanoseconds") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder("r")
      .required("id", ParquetType.INT64)
      .required("at", ParquetType.TIMESTAMP_NANOS)
      .build()
    val w = Parquet.newDatasetRecordWriter(
      root,
      schema,
      by("at", Hour).withTableProperties(Map("format-version" -> "3"))
    )
    try visits.foreach(v => w.write(Map("id" -> v.id, "at" -> v.at)))
    finally w.close()
    w.writtenFiles.map(_.partitions("at_hour")).toSet shouldBe
      visits.map(v => (v.at.getEpochSecond / 3600).toInt).toSet
  }

  test("combine transforms with identity partitions") {
    val root = newRoot()
    Parquet.writeDataset(
      root,
      visits,
      asIceberg.withPartitionBy("n").withPartitionTransform("at", Day).withBucketBy("id", 2)
    )
    specFields(root) shouldBe Seq("n" -> "identity", "at_day" -> "day", "id_bucket" -> "bucket[2]")
    read(root) shouldBe visits
  }

  test("sort rows by the source column of a transform") {
    val root = newRoot()
    Parquet.writeDataset(root, visits.reverse, by("at", Day).withSortBy(ParquetSortKey("at")))
    files(root).foreach((_, rows) => rows shouldBe rows.sortBy(_.at))
  }

  test("keep the spec when an overwrite names no partitions") {
    val root = newRoot()
    Parquet.writeDataset(root, visits, by("at", Day))
    Parquet.writeDataset(root, visits.take(6), asIceberg.withMode(ParquetWriteMode.Overwrite))
    specFields(root) shouldBe Seq("at_day" -> "day")
    check(root, visits.take(6))(v => (v.at.getEpochSecond / 86400).toInt)
  }

  test("drop a spec that doesn't fit the new schema of an overwrite") {
    def overwritten(columns: (String, ParquetType)*): Seq[(String, String)] =
      val root = newRoot()
      Parquet.writeDataset(root, visits, by("at", Day))
      val schema = columns.foldLeft(ParquetSchema.builder("r"))((b, c) => b.optional(c._1, c._2))
      val w      = Parquet.newDatasetRecordWriter(
        root,
        schema.build(),
        asIceberg.withMode(ParquetWriteMode.Overwrite)
      )
      try w.write(Map("id" -> 1L))
      finally w.close()
      specFields(root)
    val id = "id" -> ParquetType.INT64
    overwritten(id, "at" -> ParquetType.STRING) shouldBe Seq.empty
    overwritten(id, "at" -> ParquetType.TIMESTAMP_MICROS, "at_day" -> ParquetType.DATE) shouldBe
      Seq.empty
    overwritten(id, "at" -> ParquetType.TIMESTAMP_MICROS, "x" -> ParquetType.DATE) shouldBe
      Seq("at_day" -> "day")
  }

  test("reject transforms that don't fit") {
    def message(options: ParquetDatasetWriteOptions): String =
      intercept[ParquetException] {
        Parquet.writeDataset(newRoot(), visits, options)
      }.getMessage
    message(by("day", Hour)) shouldContain "hour partitions"
    message(by("user", Day)) shouldContain "day partitions"
    message(by("at", Truncate(3))) shouldContain "truncate[3] partitions"
    message(by("at", Day).withPartitionBy("at")) shouldContain "twice"
    // An identity partition of a timestamp stays refused
    message(asIceberg.withPartitionBy("at")) shouldContain "identity partitions"
    message(ParquetDatasetWriteOptions.default.withPartitionTransform("at", Day)) shouldContain
      "withPartitionTransform"
    val root = newRoot()
    Parquet.writeDataset(root, visits, by("at", Day))
    intercept[ParquetException] {
      Parquet.writeDataset(root, visits, append.withPartitionTransform("at", Hour))
    }.getMessage shouldContain "day(at)"
    intercept[IllegalArgumentException](by("user", Truncate(0)))
    intercept[IllegalArgumentException] {
      Parquet.writeDataset(
        newRoot(),
        visits,
        ParquetDatasetWriteOptions.default.withPartitionBy("at")
      )
    }
  }

end IcebergTransformWriteTest
