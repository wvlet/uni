package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.iceberg.IcebergTable.FieldIds
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

/** Struct fields a table dropped, in data files with legacy 2-level lists or without field IDs */
class TableStructFieldsTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def group(name: String, rep: Repetition, n: Int, id: Option[Int], isList: Boolean) =
    SchemaElement(name, None, None, Some(rep), Some(n), Option.when(isList)(LogicalType.List), id)

  private def int(name: String, id: Option[Int]) = SchemaElement(
    name,
    Some(PhysicalType.INT32),
    None,
    Some(Repetition.OPTIONAL),
    None,
    None,
    id
  )

  /** A table over one file with these schema elements and one row */
  private def table(
      elements: Seq[SchemaElement],
      row: Map[String, Any],
      columns: Seq[ParquetColumn],
      fieldIds: FieldIds
  ): ParquetDataset =
    val dir = FileSystem.createTempDirectory("uni-struct-fields")
    dirs = dir :: dirs
    val path   = dir.resolve("part-0.parquet")
    val root   = SchemaElement("schema", None, None, None, Some(1), None, None)
    val writer = Parquet.newRecordWriter(
      path,
      ParquetSchema.fromElements(root +: elements.toIndexedSeq)
    )
    writer.write(row)
    writer.close()
    ParquetDataset(
      s"${dir.path}/",
      IndexedSeq(DatasetFile(path.path, -1L, scala.collection.immutable.VectorMap.empty)),
      IndexedSeq.empty,
      None,
      false,
      1,
      tableFields = Some(ParquetSchema.fromColumns("schema", columns).fields),
      fieldIds = fieldIds
    )

  private val x = ParquetColumn("x", ParquetType.INT64, Repetition.OPTIONAL)

  test("a 2-level list keeps its structs when the table leaves them one field") {
    Seq("element", "items_tuple").foreach { repeated =>
      val ds = table(
        Seq(
          group("items", Repetition.OPTIONAL, 1, Some(1), isList = true),
          group(repeated, Repetition.REPEATED, 2, Some(2), isList = false),
          int("x", Some(3)),
          int("gone", Some(4))
        ),
        Map("items" -> Seq(Map("x" -> 7, "gone" -> 8))),
        Seq(
          ParquetColumn(
            "labels",
            ParquetType.ListOf(ParquetType.Struct(Seq(x)), true),
            Repetition.OPTIONAL
          )
        ),
        FieldIds(Map(1 -> "labels", 3 -> "x"), Set(1, 3, 4), None)
      )
      try ds.readRows().toSeq shouldBe Seq(Map("labels" -> Seq(Map("x" -> 7L))))
      finally ds.close()
    }
  }

  test("a renamed 2-level list of one-field structs stays a list of structs") {
    val ds = table(
      Seq(
        group("items", Repetition.OPTIONAL, 1, Some(1), isList = true),
        group("items_tuple", Repetition.REPEATED, 1, Some(2), isList = false),
        int("x", Some(3))
      ),
      Map("items" -> Seq(Map("x" -> 7))),
      Seq(
        ParquetColumn(
          "labels",
          ParquetType.ListOf(ParquetType.Struct(Seq(x)), true),
          Repetition.OPTIONAL
        )
      ),
      FieldIds(Map(1 -> "labels", 3 -> "x"), Set(1, 3), None)
    )
    try ds.readRows().toSeq shouldBe Seq(Map("labels" -> Seq(Map("x" -> 7L))))
    finally ds.close()
  }

  test("a file without field IDs that holds a dropped struct field isn't plain") {
    def of(dropped: Seq[String]): ParquetDataset = table(
      group("s", Repetition.OPTIONAL, 1 + dropped.size, None, isList = false) +: int("x", None) +:
        dropped.map(int(_, None)),
      Map("s" -> (Map("x" -> 7) ++ dropped.map(_ -> 8))),
      Seq(ParquetColumn("s", ParquetType.Struct(Seq(x)), Repetition.OPTIONAL)),
      FieldIds(Map(1 -> "s", 2 -> "x"), Set(1, 2, 3), None)
    )
    Seq(Seq("gone") -> false, Seq.empty -> true).foreach { (dropped, plain) =>
      val ds = of(dropped)
      try
        ds.readRows().toSeq shouldBe Seq(Map("s" -> Map("x" -> 7L)))
        ds.readsAsPlainFile(ds.files.head) shouldBe plain
      finally
        ds.close()
    }
  }

end TableStructFieldsTest
