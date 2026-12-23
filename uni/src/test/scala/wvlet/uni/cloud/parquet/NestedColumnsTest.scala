package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class NcGeo(lat: Option[Double], lon: Option[Double]) derives Weaver
case class NcAddress(city: Option[String], zip: Option[Int], geo: Option[NcGeo], tags: Seq[String])
    derives Weaver

case class NcRow(id: Long, address: Option[NcAddress], name: String) derives Weaver

case class NcCity(city: Option[String]) derives Weaver
case class NcCityRow(address: Option[NcCity]) derives Weaver

// An older file of the same dataset: no zip, no geo
case class NcOldAddress(city: Option[String]) derives Weaver
case class NcOldRow(id: Long, address: Option[NcOldAddress]) derives Weaver

/** `withColumns` with dotted names, for files and datasets */
class NestedColumnsTest extends UniTest:
  FileSystemInit.init()

  private val rows = (0 until 500).map { i =>
    NcRow(
      i,
      Option.when(i % 5 != 0)(
        NcAddress(
          Option.when(i % 3 != 0)(s"c${i % 7}"),
          Option.when(i % 4 != 0)(i),
          Option.when(i % 6 != 0)(NcGeo(Option.when(i % 2 == 0)(i * 0.5), Some(-i * 0.5))),
          Seq.fill(i % 3)("t")
        )
      ),
      s"n${i}"
    )
  }

  private val bytes = Parquet.writeBytes(
    rows,
    ParquetWriteOptions.default.withRowGroupSize(8 * 1024).withPageSize(1024)
  )

  /** The row map with only the struct fields at the paths */
  private def pick(row: Map[String, Any], names: Seq[String]): Map[String, Any] =
    def go(m: Map[String, Any], paths: Seq[Seq[String]]): Map[String, Any] = paths
      .groupBy(_.head)
      .map { (k, ps) =>
        val tails = ps.map(_.tail)
        k -> (
          m(k) match
            case s: Map[?, ?] if !tails.exists(_.isEmpty) =>
              go(s.asInstanceOf[Map[String, Any]], tails)
            case v =>
              v
        )
      }
    go(row, names.map(_.split('.').toSeq))

  private val selections = Seq(
    Seq("address.city"),
    Seq("id", "address.zip"),
    Seq("address.geo.lat", "id", "address.city"),
    Seq("address.tags"),
    Seq("address.geo"),
    Seq("address.city", "address"),
    Seq("address", "address.city"),
    Seq("name")
  )

  private val filters = Seq(
    None,
    Some(col("id") < 300),
    Some(col("address.zip") > 100),
    Some(col("address.city") === "c3" && col("id") > 50),
    Some(col("address").isNotNull && col("address.geo.lat").isNull)
  )

  test("read only the selected fields of a struct") {
    val f = Parquet.open(bytes)
    try
      (f.numRowGroups > 1) shouldBe true
      for
        names  <- selections
        filter <- filters
        late   <- Seq(true, false)
      do
        f.lateMaterialization = late
        val all  = filter.foldLeft(ParquetReadOptions.default)(_.withFilter(_))
        val want = f.readRows(all).map(pick(_, names)).toSeq
        (names, filter, f.readRows(all.withColumns(names*)).toSeq) shouldBe (names, filter, want)
    finally
      f.close()
  }

  test("fetch no bytes of the fields left out") {
    val f = Parquet.open(bytes)
    try
      def columns(o: ParquetReadOptions): Seq[String] = f
        .planRowGroup(0, o)
        .chunks
        .map(_.field.pathString)
      columns(ParquetReadOptions.default.withColumns("address.geo.lat", "address.city")) shouldBe
        Seq("address.city", "address.geo.lat")
      val batch = f
        .readBatches(
          ParquetReadOptions.default.withColumns("address.city").withFilter(col("id") < 10)
        )
        .next()
      batch.columns.map(_.name) shouldBe Seq("address")
      batch.columns.head.field shouldMatch { case g: ParquetField.Group =>
        g.children.map(_.name) shouldBe Seq("city")
      }
    finally
      f.close()
  }

  test("decode the selected fields into a case class") {
    val f = Parquet.open(bytes)
    try
      f.readAs[NcCityRow](ParquetReadOptions.default.withColumns("address.city")).toSeq shouldBe
        rows.map(r => NcCityRow(r.address.map(a => NcCity(a.city))))
    finally f.close()
  }

  test("reject names that select no struct field") {
    val f = Parquet.open(bytes)
    try
      def error(name: String): String =
        intercept[IllegalArgumentException] {
          f.readRows(ParquetReadOptions.default.withColumns(name)).toSeq
        }.getMessage
      error("address.nope") shouldContain "No column named address.nope"
      error("id.x") shouldContain "No column named id.x"
      error("address.tags.list") shouldContain "not a struct"
    finally
      f.close()
  }

  test("select struct fields of a dataset whose files differ") {
    if FileSystem.isBrowser then
      skip("Datasets of local files need a file system")
    val root = FileSystem.createTempDirectory("uni-parquet-nested-columns")
    try
      val old = rows.map(r => NcOldRow(r.id, r.address.map(a => NcOldAddress(a.city))))
      for (p, b) <- Seq("1" -> bytes, "2" -> Parquet.writeBytes(old)) do
        FileSystem.createDirectory(root.resolve(s"p=${p}"))
        FileSystem.writeBytes(root.resolve(s"p=${p}").resolve("data.parquet"), b)
      val ds = Parquet.dataset(root.path)
      try
        for
          names  <- selections.map(_ :+ "p")
          filter <- filters
          push   <- Seq(true, false)
        do
          ds.pushDownFilters = push
          val all  = filter.foldLeft(ParquetReadOptions.default)(_.withFilter(_))
          val want = ds.readRows(all).map(pick(_, names)).toSeq
          (names, filter, ds.readRows(all.withColumns(names*)).toSeq) shouldBe (names, filter, want)
        intercept[IllegalArgumentException] {
          ds.readRows(ParquetReadOptions.default.withColumns("address.nope")).toSeq
        }.getMessage shouldContain "address.nope"
      finally
        ds.close()
    finally
      FileSystem.deleteRecursively(root)
  }

  test("keep every file's VARIANT layout when a column is read for the filter alone") {
    if FileSystem.isBrowser then
      skip("The test files are local files")
    val ds = Parquet.dataset(
      Seq("types", "array", "object").map(n => TestFiles.path(s"duckdb/variant_${n}.parquet").path)
    )
    try
      val filter = ParquetReadOptions.default.withFilter(col("id") >= 0)
      // As JSON, since some of the values are byte arrays
      def values(o: ParquetReadOptions): Seq[String] = ds.readJson(o).map(_.get("v").toString).toSeq
      val want                                       = values(filter)
      want.exists(_.contains("n1")) shouldBe true
      values(filter.withColumns("v")) shouldBe want
      // A filter on a part of a VARIANT reads all of it
      val part = ParquetReadOptions.default.withFilter(col("v.metadata").isNotNull)
      ds.readRows(part).size shouldBe
        ds.readRows(ParquetReadOptions.default.withFilter(col("v").isNotNull)).size
      ds.readRows(part.withColumns("id")).next().keySet shouldBe Set("id")
    finally
      ds.close()
  }

  test("read one leaf for the nulls of a struct that lacks the selected fields") {
    val f = Parquet.open(bytes)
    try
      def names(selected: String*): Seq[String] = ColumnSelection.namesInFile(f.schema, selected)
      names("id", "address.nope") shouldBe Seq("id", "address.zip")
      names("address.city", "address.nope") shouldBe Seq("address.city")
      names("address.nope.deeper") shouldBe Seq("address.zip")
      names("address.geo.nope", "address.city") shouldBe Seq("address.city", "address.geo.lat")
      names("nope", "nope.x") shouldBe Seq.empty
    finally
      f.close()
  }

  test("write a batch with selected struct fields") {
    val f = Parquet.open(bytes)
    try
      val names = Seq("id", "address.city", "address.geo.lon")
      val out   = java.io.ByteArrayOutputStream()
      val w     = Parquet.newBatchWriter(out, f.schema.select(names*))
      try f.readBatches(ParquetReadOptions.default.withColumns(names*)).foreach(w.write)
      finally w.close()
      val copy = Parquet.open(out.toByteArray)
      try copy.readRows().toSeq shouldBe f.readRows().map(pick(_, names)).toSeq
      finally copy.close()
    finally
      f.close()
  }

end NestedColumnsTest
