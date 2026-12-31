package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.CloudRest
import wvlet.uni.cloud.arrow.Arrow
import wvlet.uni.cloud.arrow.ArrowField
import wvlet.uni.cloud.arrow.ArrowSchema
import wvlet.uni.cloud.arrow.ArrowType
import wvlet.uni.cloud.delta.DeltaLog
import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.test.UniTest
import wvlet.uni.text.csv.CSV
import wvlet.uni.util.CollisionSafeMap
import wvlet.uni.util.CollisionSafeMapTest.colliding
import wvlet.uni.weaver.Weaver

import java.io.ByteArrayInputStream
import scala.collection.immutable.TreeMap

case class NamedRow(id: Long) derives Weaver

/**
  * Names from files and catalogs that share one hash code. A hash map compares every pair of them,
  * so many of them must become a tree map.
  */
class CollidingNamesTest extends UniTest:
  FileSystemInit.init()

  private val n     = 100
  private val names = (0 until n).map(colliding)

  private def treeOf(m: Map[String, ?]): Unit =
    m.size shouldBe n
    m.keySet shouldBe names.toSet
    m.isInstanceOf[TreeMap[?, ?]] shouldBe true

  private def strings(names: Seq[String]): JSONObject = JSONObject(
    names.map(k => k -> JSONString("v"))
  )

  // Takes over 10 seconds when each pair of names is compared
  private def inTime(body: => Unit): Unit =
    val start = System.nanoTime()
    body
    (System.nanoTime() - start < 5_000_000_000L) shouldBe true

  test("Delta partition values") {
    treeOf(DeltaLog.partitionValues(JSONObject(Seq("partitionValues" -> strings(names)))))
  }

  test("string maps of catalog responses") {
    treeOf(CloudRest.stringMap(strings(names)))
  }

  test("vended storage settings merged from a catalog") {
    val vended = CloudRest.stringMap(strings(names))
    val table  = IcebergLoadedTable(
      IcebergTableId.of("db", "t"),
      None,
      JSONObject(Seq.empty),
      Map(names.head -> "table"),
      Seq(IcebergStorageCredential("s3://", vended))
    )
    treeOf(table.storageConfigFor("s3://bucket/t"))
    table.storageConfigFor("s3://bucket/t")(names.head) shouldBe "v"
  }

  test("Avro metadata, maps, and records") {
    val fields = names.map(k => s"""{"name":"${k}","type":"long"}""").mkString(",")
    val row    = names.zipWithIndex.map((k, i) => k -> i.toLong).toMap
    val record = Avro.read(
      Avro.write(
        s"""{"type":"record","name":"R","fields":[${fields}]}""",
        names.map(_ -> "v"),
        Seq(row)
      ),
      "r.avro"
    )
    names.foreach(k => record.meta(k) shouldBe Some("v"))
    (record.metadata.isInstanceOf[TreeMap[?, ?]]) shouldBe true
    treeOf(record.records.head.asInstanceOf[Map[String, Any]])
    val map = Avro.read(
      Avro.write("""{"type":"map","values":"long"}""", Seq.empty, Seq(row)),
      "m.avro"
    )
    treeOf(map.records.head.asInstanceOf[Map[String, Any]])
  }

  private def refs(names: Seq[String], id: Long): JSONObject = JSONObject(
    Seq(
      "refs" ->
        JSONObject(
          names.map(k =>
            k -> JSONObject(Seq("snapshot-id" -> JSONLong(id), "type" -> JSONString("tag")))
          )
        )
    )
  )

  test("Iceberg branches and tags of a commit") {
    val many = (0 until 30000).map(colliding)
    inTime {
      IcebergRestCommit.diff(refs(many, 1), refs(many, 1)).isEmpty shouldBe true
    }
  }

  test("Iceberg table properties, branches, and tags") {
    val root = FileSystem.createTempDirectory("uni-colliding-names")
    try
      val table = root.resolve("t").path
      Parquet.writeDataset(
        table,
        Seq(NamedRow(1)),
        ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Iceberg)
      )
      val path     = IOPath.parse(s"${table}/metadata/v1.metadata.json")
      val metadata = JSON.parse(FileSystem.readString(path)).asInstanceOf[JSONObject]
      val id       =
        metadata
          .get("current-snapshot-id")
          .collect { case JSONLong(v) =>
            v
          }
          .get
      val many = (0 until 30000).map(colliding)
      FileSystem.writeString(
        path,
        JSONObject(
          metadata.v.filterNot((k, _) => k == "refs" || k == "properties") ++ refs(many, id).v :+
            ("properties" -> strings(many))
        ).toJSON
      )
      inTime {
        val ds = Parquet.dataset(table, ParquetDatasetOptions.default.withSnapshotRef(many.last))
        try ds.readAs[NamedRow]().toSeq shouldBe Seq(NamedRow(1))
        finally ds.close()
      }
    finally
      FileSystem.deleteRecursively(root)
    end try
  }

  test("Arrow schema metadata") {
    val schema = ArrowSchema(
      IndexedSeq(ArrowField("id", ArrowType.Int(64, true), nullable = true)),
      names.map(_ -> "v").toMap
    )
    val reader = Arrow.openStream(ByteArrayInputStream(Arrow.toStreamBytes(schema, Seq.empty)))
    try treeOf(reader.schema.metadata)
    finally reader.close()
  }

  test("CSV columns") {
    val many = (0 until 30000).map(colliding)
    val row  = CollisionSafeMap.from(many.zipWithIndex)
    inTime {
      CSV.write(Seq(row)).linesIterator.size shouldBe 2
    }
  }

end CollidingNamesTest
