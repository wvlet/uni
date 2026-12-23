package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

import java.io.ByteArrayOutputStream

/** `withStrictSchema` and `withHivePartitioning` */
class DatasetOptionsTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): IOPath =
    if FileSystem.isBrowser then
      skip("Datasets of local files need a file system")
    val root = FileSystem.createTempDirectory("uni-parquet-dataset-options")
    dirs = root :: dirs
    root

  private def file(columns: ParquetColumn*)(row: Any*): Array[Byte] =
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, ParquetSchema.fromColumns("schema", columns))
    try w.write(row)
    finally w.close()
    out.toByteArray

  /** A root with one file in each folder */
  private def dataset(files: (String, Array[Byte])*): IOPath =
    val root = newRoot()
    files.foreach { (folder, bytes) =>
      val dir = root.resolve(folder)
      FileSystem.createDirectory(dir)
      FileSystem.writeBytes(dir.resolve("data.parquet"), bytes)
    }
    root

  private def read(
      root: IOPath,
      options: ParquetDatasetOptions,
      readOptions: ParquetReadOptions = ParquetReadOptions.default
  ): Seq[Map[String, Any]] =
    val ds = Parquet.dataset(root.path, options)
    try ds.readRows(readOptions).toSeq
    finally ds.close()

  private val id     = ParquetColumn.required("id", ParquetType.INT32)
  private val name   = ParquetColumn.optional("name", ParquetType.STRING)
  private val strict = ParquetDatasetOptions.default.withStrictSchema(true)

  test("read files with the same columns in any order under a strict schema") {
    val root = dataset("p=1" -> file(id, name)(1, "a"), "p=2" -> file(name, id)("b", 2))
    read(root, strict).map(r => (r("id"), r("name"), r("p"))) shouldBe
      Seq((1, "a", "1"), (2, "b", "2"))
  }

  test("fail a strict read when a file's columns differ") {
    def struct(x: ParquetColumn*) = ParquetColumn.optional("s", ParquetType.struct(x*))
    val int                       = ParquetColumn.optional("x", ParquetType.INT32)
    val long                      = ParquetColumn.optional("x", ParquetType.INT64)
    for (other, message) <- Seq(
        file(id)(1)                                                          -> "no column name",
        file(id, name, int)(1, "a", 1)                                       -> "another column, x",
        file(ParquetColumn.required("id", ParquetType.INT64), name)(1L, "a") -> "column id is",
        file(ParquetColumn.optional("id", ParquetType.INT32), name)(1, "a")  -> "optional INT32"
      )
    do
      val root = dataset("p=1" -> file(id, name)(1, "a"), "p=2" -> other)
      val e    = intercept[ParquetException](read(root, strict))
      e.getMessage shouldContain message
      e.getMessage shouldContain "p=2"
      // By default the same files merge, and a file that the filter skips isn't checked
      read(root, ParquetDatasetOptions.default).size shouldBe 2
      read(root, strict, ParquetReadOptions.default.withFilter(col("p") === "1")).size shouldBe 1
    val nested = dataset(
      "p=1" -> file(struct(int))(Map("x" -> 1)),
      "p=2" -> file(struct(long))(Map("x" -> 1L))
    )
    intercept[ParquetException](read(nested, strict)).getMessage shouldContain "column s.x is"
  }

  test("accept different layouts of the same type under a strict schema") {
    val nested = Seq(
      ParquetColumn.optional("l", ParquetType.list(ParquetType.INT32)),
      ParquetColumn.optional("m", ParquetType.map(ParquetType.STRING, ParquetType.INT64)),
      ParquetColumn.optional(
        "s",
        ParquetType.struct(
          ParquetColumn.optional("x", ParquetType.INT32),
          ParquetColumn.optional("y", ParquetType.STRING)
        )
      )
    )
    val row = Seq(Seq(1, 2), Map("a" -> 1L), Map("x" -> 1, "y" -> "b"))
    // Other names for the wrappers, other struct field order, and annotated integers
    def relayout(f: ParquetField): ParquetField =
      val rename = Map(
        "list"      -> "bag",
        "element"   -> "item",
        "key_value" -> "entries",
        "key"       -> "k",
        "value"     -> "v"
      )
      f match
        case p: ParquetField.Primitive =>
          val annotated =
            if p.physicalType == PhysicalType.INT32 then
              Some(LogicalType.Integer(32, true))
            else
              p.logicalType
          p.copy(name = rename.getOrElse(p.name, p.name), logicalType = annotated)
        case g: ParquetField.Group =>
          val children = g.children.map(relayout)
          g.copy(
            name = rename.getOrElse(g.name, g.name),
            children =
              if g.name == "s" then
                children.reverse
              else
                children
          )
    val schema = ParquetSchema.fromColumns("schema", nested)
    val moved  = ParquetSchema(schema.root.copy(children = schema.root.children.map(relayout)))
    val other  = ParquetSchema.fromElements(SchemaElements.of(moved))
    def write(schema: ParquetSchema): Array[Byte] =
      val out = ByteArrayOutputStream()
      val w   = Parquet.newRecordWriter(out, schema)
      try w.write(row)
      finally w.close()
      out.toByteArray
    val root = dataset("p=1" -> write(schema), "p=2" -> write(other))
    val rows = read(root, strict).map(_ - "p")
    rows shouldBe read(root, ParquetDatasetOptions.default).map(_ - "p")
    rows.size shouldBe 2
    // Two files that shred a VARIANT into different fields
    def variant(name: String) =
      val f = Parquet.open(TestFiles.bytes(s"duckdb/variant_${name}.parquet"))
      try f.schema.field("v").toIndexedSeq
      finally f.close()
    ParquetDataset.schemaDifference(variant("types"), variant("object")) shouldBe None
  }

  test("read key=value folders as plain folders") {
    val off = ParquetDatasetOptions.default.withHivePartitioning(false)
    // Folders whose keys differ are an error as partitions
    val root = dataset("a=1" -> file(id, name)(1, "a"), "b=2" -> file(id, name)(2, "b"))
    intercept[ParquetException](read(root, ParquetDatasetOptions.default))
    read(root, off).map(_.keySet) shouldBe Seq(Set("id", "name"), Set("id", "name"))
    // A column of the files with the folder's key is read from the files
    val own = dataset("id=7" -> file(id, name)(1, "a"))
    read(own, off).map(_("id")) shouldBe Seq(1)
    intercept[IllegalArgumentException] {
      read(root, off.withPartitionType("a", ParquetType.INT32))
    }.getMessage shouldContain "withHivePartitioning(false)"
  }

  test("ignore recorded partition types without partition columns") {
    val root = newRoot()
    val w    = Parquet.newDatasetRecordWriter(
      root.path,
      ParquetSchema.fromColumns("schema", Seq(id, name)),
      ParquetDatasetWriteOptions.default.withPartitionBy("name")
    )
    try w.write(Seq(1, "a"))
    finally w.close()
    read(root, ParquetDatasetOptions.default.withHivePartitioning(false)) shouldBe
      Seq(Map("id" -> 1))
  }

  test("reject both options for a table") {
    val root = newRoot()
    val w    = Parquet.newDatasetRecordWriter(
      root.path,
      ParquetSchema.fromColumns("schema", Seq(id, name)),
      ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Delta)
    )
    try w.write(Seq(1, "a"))
    finally w.close()
    for o <- Seq(strict, ParquetDatasetOptions.default.withHivePartitioning(false)) do
      intercept[IllegalArgumentException](read(root, o)).getMessage shouldContain "is a table"
  }

end DatasetOptionsTest
