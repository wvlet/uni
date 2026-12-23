package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.time.Instant
import java.time.LocalDate

case class RepartitionRow(id: Long, name: Option[String], at: Option[Instant], day: LocalDate)
    derives Weaver

/** Compaction that moves the files of older partition specs to the current spec */
class IcebergRepartitionTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val start = Instant.parse("1969-12-30T00:00:00Z")

  private val rows = (0 until 300).map { i =>
    RepartitionRow(
      (i * 37L) % 301L,
      Option.when(i % 10 != 0)(s"${Seq("a/b", "é=", "zz")(i % 3)}${i % 2}"),
      Option.when(i % 7 != 0)(start.plusSeconds(i * 1000L)),
      LocalDate.ofEpochDay(i % 4 - 2)
    )
  }

  private val options = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  private val repartition = IcebergCompactionOptions.default.withRepartitioning(true)

  /**
    * An unpartitioned table of three files whose current spec has these fields: (column ID,
    * transform)
    */
  private def table(fields: Seq[(Int, String)], properties: Map[String, String] = Map.empty) =
    val root = newRoot()
    rows
      .grouped(100)
      .zipWithIndex
      .foreach { (rs, i) =>
        Parquet.writeDataset(
          root,
          rs,
          if i == 0 then
            options.withTableProperties(properties)
          else
            options.withMode(ParquetWriteMode.Append)
        )
      }
    val spec = fields
      .zipWithIndex
      .map { case ((id, t), i) =>
        s"""{"name":"p${i}","transform":"${t}","source-id":${id},"field-id":${1000 + i}}"""
      }
      .mkString(",")
    val json = metadata(root, 3).toJSON
    val out  = json
      .replace("\"default-spec-id\":0", "\"default-spec-id\":1")
      .replace("\"partition-specs\":[", s""""partition-specs":[{"spec-id":1,"fields":[${spec}]},""")
      .replace("\"last-partition-id\":999", s"\"last-partition-id\":${999 + fields.size}")
    out.contains(""""default-spec-id":1,""") || out.contains(""""default-spec-id":1}""") shouldBe
      true
    out shouldContain "\"p0\""
    FileSystem.writeString(IOPath.parse(s"${root}/metadata/v3.metadata.json"), out)
    root

  end table

  private def read(root: String): Seq[RepartitionRow] =
    val ds = Parquet.dataset(root)
    try ds.readAs[RepartitionRow]().toSeq.sortBy(_.id)
    finally ds.close()

  // The rows of each live file, with its partition record
  private def partitions(root: String): Seq[(Map[String, Any], Seq[RepartitionRow])] = liveFiles(
    root
  ).map { f =>
    val name = f("file_path").toString
    val ds   = Parquet.dataset(root)
    try
      // Local paths have `\` separators on Windows, and the manifest's have `/`
      val file = ds.files.find(x => name.endsWith(x.path.replace('\\', '/'))).get
      f("partition").asInstanceOf[Map[String, Any]] ->
        ds.withFiles(Seq(file)).readAs[RepartitionRow]().toSeq
    finally
      ds.close()
  }

  test("move files to the current spec, with each row in its partition") {
    // Two fields on one column, which a write to the table refuses
    val root = table(
      Seq(3 -> "day", 2 -> "truncate[2]", 1 -> "bucket[2]", 1 -> "truncate[200]", 4 -> "identity"),
      v3
    )
    Iceberg.deleteRows(root, col("id") === 5L) shouldBe 1L
    val expected = rows.filter(_.id != 5L).sortBy(_.id)
    val ids      = IcebergLineage.of(root)
    val c        = Iceberg.compactTable(root, repartition)
    c.removedDataFiles shouldBe 3
    c.rows shouldBe 299L
    read(root) shouldBe expected
    IcebergLineage.of(root) shouldBe ids
    IcebergLineage.live(root).data.map(_.specId).toSet shouldBe Set(1)
    IcebergLineage.live(root).deletes shouldBe Seq.empty
    val files = partitions(root)
    files.map(_._1).distinct.size shouldBe files.size
    files.foreach { (p, rs) =>
      rs.foreach { r =>
        p shouldBe
          Map(
            "p0" -> r.at.map(t => Math.floorDiv(t.getEpochSecond, 86400L).toInt).orNull[Any],
            "p1" -> r.name.map(_.take(2)).orNull,
            "p2" -> IcebergBucket.of(r.id, 2),
            "p3" -> Math.floorDiv(r.id, 200L) * 200L,
            "p4" -> r.day.toEpochDay.toInt
          )
      }
    }
    // Nothing is left to move
    Iceberg.compactTable(root, repartition.noFileMerging()) shouldBe IcebergCompaction.empty
  }

  test("filters skip the repartitioned files by their partition values") {
    val root = table(Seq(4 -> "identity"))
    // Without the option, files stay in their spec
    Iceberg.compactTable(root, IcebergCompactionOptions.default.withMinInputFiles(2))
    IcebergLineage.live(root).data.map(_.specId) shouldBe Seq(0)
    // A small budget sorts the rows in runs
    Iceberg.compactTable(root, repartition.withMaxSortBytes(1000)).addedDataFiles shouldBe 4
    val ds = Parquet.dataset(root)
    try
      val day = LocalDate.of(1969, 12, 31)
      val opt = ParquetReadOptions.default.withFilter(col("day") === day)
      ds.selectFiles(opt).size shouldBe 1
      ds.readAs[RepartitionRow](opt).toSeq.sortBy(_.id) shouldBe
        rows.filter(_.day == day).sortBy(_.id)
      ds.files.forall(_.path.contains("p0=")) shouldBe true
    finally
      ds.close()
    // Appends to the current spec work as before
    Parquet.writeDataset(root, rows.take(1), options.withMode(ParquetWriteMode.Append))
    read(root).size shouldBe 301
  }

  test("repartition only files of older specs, and only those the filter may match") {
    val root = table(Seq(4 -> "identity"))
    Iceberg.compactTable(root, repartition.withFilter(col("id") === -1L)) shouldBe
      IcebergCompaction.empty
    Parquet.writeDataset(root, rows.take(1), options.withMode(ParquetWriteMode.Append))
    Iceberg.compactTable(root, repartition).removedDataFiles shouldBe 3
    read(root).size shouldBe 301
  }

  test("refuse a current spec that Uni can't compute, writing no file") {
    val root  = table(Seq(1 -> "zorder"))
    val files = IcebergLineage.live(root).data.size
    intercept[ParquetException] {
      Iceberg.compactTable(root, repartition)
    }.getMessage shouldContain "zorder"
    FileSystem.list(IOPath.parse(s"${root}/data")).size shouldBe files
  }

  test("plan a repartitioning again when an equality delete was added meanwhile") {
    val root   = hadoopCopy("equality_deletes")
    val now    = IcebergLineage.live(root)
    val before = now.copy(deletes = now.deletes.filter(_.content != 2))
    val scoped = now.deletes.exists(d => d.content == 2 && !now.unpartitioned(d.specId))
    val target = DatasetTarget.Local(IOPath.parse(root))
    val layout = DatasetWriterCore.icebergLayout(target)

    def canRebase(plan: IcebergWrite.CompactionPlan): Boolean = DatasetWriterCore.runStepsSync(
      target,
      IcebergWrite.canRebase(layout, plan)(now.table)
    )
    val none = IndexedSeq.empty
    canRebase(IcebergWrite.CompactionPlan(before, IndexedSeq(now.data), none, none)) shouldBe true
    scoped shouldBe true
    canRebase(IcebergWrite.CompactionPlan(before, none, now.data, none)) shouldBe false
  }

end IcebergRepartitionTest
