package wvlet.uni.cloud.parquet

import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.cloud.parquet.format.SchemaElement
import wvlet.uni.cloud.parquet.format.SortingColumn
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.test.UniTest

/** Sorting rows within partitions: `ParquetDatasetWriteOptions.withSortBy` */
class DatasetSortTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): IOPath =
    if FileSystem.isBrowser then
      skip("Dataset writers use local directories, which browsers don't have")
    val root = FileSystem.createTempDirectory("uni-parquet-dataset-sort")
    dirs = root :: dirs
    root

  // Ids shuffled, so arrival order is not the sort order
  private val sales =
    for i <- scala.util.Random(42).shuffle((0 until 60).toList)
    yield Sale(
      i.toLong,
      i * 1.5,
      Seq("2026-11-19", "2026-11-20")(i % 2),
      if i % 3 == 0 then
        "JP"
      else
        "US"
    )

  private val byDt = ParquetDatasetWriteOptions.default.withPartitionBy("dt")

  /** The rows of each written file, in file order */
  private def fileRows(written: Seq[WrittenFile]): Seq[(WrittenFile, Seq[Map[String, Any]])] =
    written.map { w =>
      val f = Parquet.open(w.path)
      try (w, f.readRows().toSeq)
      finally f.close()
    }

  private def sortingColumns(path: String): Seq[IndexedSeq[SortingColumn]] =
    val f = Parquet.open(path)
    try f.rowGroups.map(_.sortingColumns)
    finally f.close()

  test("sort each partition's rows and record sorting_columns") {
    val root    = newRoot()
    val written = Parquet.writeDataset(
      root.path,
      sales,
      byDt.withSortBy(ParquetSortKey.desc("amount"))
    )
    written.size shouldBe 2
    fileRows(written).foreach { (w, rows) =>
      val amounts = rows.map(_("amount").asInstanceOf[Double])
      amounts shouldBe amounts.sorted.reverse
      rows.size shouldBe 30
    }
    // The file schema is id, amount, country: amount is leaf 1
    sortingColumns(written.head.path) shouldBe
      Seq(IndexedSeq(SortingColumn(1, descending = true, nullsFirst = false)))
  }

  test("roll files within a run so they cover consecutive ranges") {
    val root    = newRoot()
    val written = Parquet.writeDataset(
      root.path,
      sales,
      byDt.withSortBy("id").withMaxRowsPerFile(7)
    )
    written.map(_.numRows).sum shouldBe 60L
    written
      .groupBy(_.partitions("dt"))
      .values
      .foreach { files =>
        // Files are named in write order, so their ids continue where the previous file ended
        val ids = fileRows(files.sortBy(_.path)).flatMap(_._2.map(_("id").asInstanceOf[Long]))
        ids shouldBe ids.sorted
        ids.size shouldBe 30
      }
  }

  test("sort by several keys with nulls and keep ties in arrival order") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder()
      .required("seq", ParquetType.INT32)
      .optional("group", ParquetType.STRING)
      .optional("score", ParquetType.DOUBLE)
      .build()
    val rows = Seq(
      (0, "b", 1.0),
      (1, null, 2.0),
      (2, "a", Double.NaN),
      (3, "a", 1.0),
      (4, "b", 1.0),
      (5, "a", 3.0),
      (6, null, 1.0)
    )
    def write(options: ParquetDatasetWriteOptions): Seq[Int] =
      val dir = newRoot()
      val w   = Parquet.newDatasetRecordWriter(dir.path, schema, options)
      rows.foreach((s, g, x) => w.write(Map("seq" -> s, "group" -> g, "score" -> x)))
      w.close()
      fileRows(w.writtenFiles).flatMap(_._2.map(_("seq").asInstanceOf[Int]))

    // Nulls last, NaN after every number, ties in arrival order
    write(ParquetDatasetWriteOptions.default.withSortBy("group", "score")) shouldBe
      Seq(3, 5, 2, 0, 4, 6, 1)
    write(
      ParquetDatasetWriteOptions
        .default
        .withSortBy(ParquetSortKey.desc("group").withNullsFirst(true), ParquetSortKey.asc("score"))
    ) shouldBe Seq(6, 1, 0, 4, 3, 5, 2)
  }

  test("order strings by UTF-8 bytes and unsigned integers as unsigned") {
    val schema = ParquetSchema
      .builder()
      .required("s", ParquetType.STRING)
      .required(
        "u",
        ParquetType.Primitive(PhysicalType.INT32, Some(LogicalType.Integer(32, false)))
      )
      .build()
    // U+FFFF sorts before U+1F600 in UTF-8, but after it in UTF-16 (String.compareTo)
    val strings = Seq("😀", "￿", "a")
    // 0xF0000000 is stored as a negative Int
    val unsigned                     = Seq(0xf0000000L, 1L, 0x7fffffffL)
    def write(key: String): Seq[Any] =
      val dir = newRoot()
      val w   = Parquet.newDatasetRecordWriter(
        dir.path,
        schema,
        ParquetDatasetWriteOptions.default.withSortBy(key)
      )
      strings.zip(unsigned).foreach((s, u) => w.write(Map("s" -> s, "u" -> u)))
      w.close()
      fileRows(w.writtenFiles).flatMap(_._2.map(_(key)))

    write("s") shouldBe Seq("a", "￿", "😀")
    write("u").map(_.asInstanceOf[Long]) shouldBe Seq(1L, 0x7fffffffL, 0xf0000000L)
  }

  test("sort column batches across several batches") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT64)
      .required("dt", ParquetType.STRING)
      .optional("tags", ParquetType.list(ParquetType.STRING))
      .build()
    val f    = (n: String) => schema.field(n).get
    val tagF = f("tags").asInstanceOf[ParquetField.Group]
    val elem = tagF.children(0).asInstanceOf[ParquetField.Group].children(0)
    def batch(ids: Seq[Long]): ColumnBatch =
      val n = ids.size
      ColumnBatch(
        n,
        IndexedSeq(
          LongColumn(f("id"), ids.toArray, null),
          BinaryColumn(
            f("dt"),
            Array.tabulate(n + 1)(i => i * 10),
            ids.map(i => s"2026-11-${19 + (i % 2)}").mkString.getBytes("UTF-8"),
            null
          ),
          // Each row's tag is its id, so the test can check tags travel with their rows
          {
            val tags = ids.map(_.toString)
            ListColumn(
              tagF,
              Array.range(0, n + 1),
              BinaryColumn(
                elem,
                tags.scanLeft(0)(_ + _.length).toArray,
                tags.mkString.getBytes("UTF-8"),
                null
              ),
              null
            )
          }
        )
      )
    val w = Parquet.newDatasetBatchWriter(root.path, schema, byDt.withSortBy("id"))
    w.write(batch(Seq(9L, 3L, 4L, 0L)))
    w.write(batch(Seq(7L, 2L, 1L)))
    // Columns in another order: held batches are joined in schema order
    val last = batch(Seq(8L, 5L, 6L))
    w.write(ColumnBatch(last.numRows, last.columns.reverse))
    w.close()
    w.numRows shouldBe 10L
    fileRows(w.writtenFiles).foreach { (wf, rows) =>
      val ids = rows.map(_("id").asInstanceOf[Long])
      ids shouldBe ids.sorted
      rows.map(_("tags")) shouldBe ids.map(i => Seq(i.toString))
    }
    w.writtenFiles.map(_.numRows).sum shouldBe 10L
  }

  test("write the largest partition early when held rows exceed the budget") {
    val root    = newRoot()
    val written = Parquet.writeDataset(
      root.path,
      sales,
      byDt.withSortBy("id").withMaxBufferedBytes(300)
    )
    written.map(_.numRows).sum shouldBe 60L
    // More than one run per partition, and every file still sorted
    (written.size > 2) shouldBe true
    fileRows(written).foreach { (_, rows) =>
      val ids = rows.map(_("id").asInstanceOf[Long])
      ids shouldBe ids.sorted
    }
    val ds = Parquet.dataset(root.path)
    try ds.readAs[Sale]().toSeq.sortBy(_.id) shouldBe sales.sortBy(_.id)
    finally ds.close()
  }

  test("check sort columns when the writer is created") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT64)
      .required("dt", ParquetType.STRING)
      .optional("tags", ParquetType.list(ParquetType.STRING))
      .optional(
        "half",
        ParquetType.Primitive(PhysicalType.FIXED_LEN_BYTE_ARRAY, Some(LogicalType.Float16), 2)
      )
      .build()
    def fails(options: ParquetDatasetWriteOptions): String =
      intercept[IllegalArgumentException] {
        Parquet.newDatasetRecordWriter(root.path, schema, options).abort()
      }.getMessage

    fails(byDt.withSortBy("nope")) shouldContain "not a column of the files"
    fails(byDt.withSortBy("dt")) shouldContain "is a partition column"
    fails(byDt.withSortBy("tags")) shouldContain "top-level primitive"
    fails(byDt.withSortBy("half")) shouldContain "no defined sort order"
    intercept[IllegalArgumentException] {
      byDt.withSortBy("id", "id")
    }
  }

  private type TypeCase = (PhysicalType, Option[LogicalType], Int)

  // Every (physical type, logical type, length) that can be a sort key, with values in sort order.
  // Where the signed, unsigned, and little-endian orders can disagree, the values make them.
  private val sortable: Seq[(TypeCase, Seq[Any])] =
    import LogicalType.*
    import PhysicalType.*
    val ints   = Seq(Int.MinValue, -1, 1, 256, Int.MaxValue)
    val uints  = Seq(1, 256, Int.MaxValue, Int.MinValue, -1)
    val longs  = Seq(Long.MinValue, -1L, 1L, 256L, 1L << 40)
    val ulongs = Seq(1L, 256L, 1L << 40, Long.MinValue, -1L)
    val small  = Seq(-128, -1, 1, 2, 127)
    val usmall = Seq(0, 1, 2, 128, 255)
    val times  = Seq(0, 1, 255, 256, 86399999)
    val timesL = times.map(_.toLong)
    val text   = Seq("a", "é", "￿", "😀").map(_.getBytes("UTF-8").toSeq)
    val bytes  = Seq(Seq(0, 1), Seq(0, 0xff), Seq(1, 0), Seq(0x80, 0), Seq(0xff, 0xff))
    val dec    = Seq(Seq(0x80, 0), Seq(0xff, 0xff), Seq(0, 1), Seq(1, 0), Seq(0x7f, 0))
    def b(vs: Seq[Seq[Int]], pad: Int = 0): Seq[Seq[Byte]] = vs.map(v =>
      (v ++ Seq.fill(pad)(0)).map(_.toByte)
    )
    val decimal = Some(Decimal(0, 4))
    Seq[(TypeCase, Seq[Any])](
      (BOOLEAN, None, 0)                            -> Seq(false, true),
      (FLOAT, None, 0)                              -> Seq(-2.0f, -0.5f, 0.5f, 256.0f, Float.NaN),
      (DOUBLE, None, 0)                             -> Seq(-2.0, -0.5, 0.5, 256.0, Double.NaN),
      (INT32, None, 0)                              -> ints,
      (INT32, Some(Integer(8, true)), 0)            -> small,
      (INT32, Some(Integer(16, true)), 0)           -> small,
      (INT32, Some(Integer(32, true)), 0)           -> ints,
      (INT32, Some(Integer(8, false)), 0)           -> usmall,
      (INT32, Some(Integer(16, false)), 0)          -> usmall,
      (INT32, Some(Integer(32, false)), 0)          -> uints,
      (INT32, Some(Date), 0)                        -> ints,
      (INT32, Some(Time(true, TimeUnit.MILLIS)), 0) -> times,
      (INT32, decimal, 0)                           -> Seq(-9999, -1, 1, 256, 9999),
      (INT64, None, 0)                              -> longs,
      (INT64, Some(Integer(64, true)), 0)           -> longs,
      (INT64, Some(Integer(64, false)), 0)          -> ulongs,
      (INT64, Some(Time(true, TimeUnit.MICROS)), 0) -> timesL,
      (INT64, Some(Time(true, TimeUnit.NANOS)), 0)  -> timesL,
      (INT64, decimal, 0)                           -> Seq(-9999L, -1L, 1L, 256L, 9999L),
      (BYTE_ARRAY, None, 0)                         -> b(bytes),
      (BYTE_ARRAY, Some(String), 0)                 -> text,
      (BYTE_ARRAY, Some(Enum), 0)                   -> text,
      (BYTE_ARRAY, Some(Json), 0)                   -> text,
      (BYTE_ARRAY, Some(Bson), 0)                   -> b(bytes),
      // Of different lengths: -256, -1, 1, 256
      (BYTE_ARRAY, decimal, 0) -> b(Seq(Seq(0xff, 0), Seq(0xff), Seq(1), Seq(1, 0)))
    ) ++
      TimeUnit.values.toSeq.map(u => ((INT64, Some(Timestamp(true, u)), 0): TypeCase) -> longs) ++
      Seq(2, 12, 16).flatMap { n =>
        Seq[(TypeCase, Seq[Any])](
          (FIXED_LEN_BYTE_ARRAY, None, n)    -> b(bytes, n - 2),
          (FIXED_LEN_BYTE_ARRAY, decimal, n) -> b(dec, n - 2)
        )
      } ++ Seq[(TypeCase, Seq[Any])]((FIXED_LEN_BYTE_ARRAY, Some(Uuid), 16) -> b(bytes, 14))

  end sortable

  private def schemaOf(c: TypeCase): ParquetSchema = ParquetSchema
    .builder()
    .required("id", ParquetType.INT64)
    .required("x", ParquetType.Primitive(c._1, c._2, c._3))
    .build()

  private val byX = ParquetDatasetWriteOptions.default.withSortBy("x")

  test("sort every type with a defined order by it") {
    sortable.foreach { (c, sorted) =>
      val schema = schemaOf(c)
      val x      = schema.field("x").get
      val n      = sorted.size
      val order  = scala.util.Random(1).shuffle((0 until n).reverse.toList)
      val values = order.map(sorted(_))
      val vector =
        c._1 match
          case PhysicalType.BOOLEAN =>
            BooleanColumn(x, values.map(_.asInstanceOf[Boolean]).toArray, null)
          case PhysicalType.INT32 =>
            IntColumn(x, values.map(_.asInstanceOf[Int]).toArray, null)
          case PhysicalType.INT64 =>
            LongColumn(x, values.map(_.asInstanceOf[Long]).toArray, null)
          case PhysicalType.FLOAT =>
            FloatColumn(x, values.map(_.asInstanceOf[Float]).toArray, null)
          case PhysicalType.DOUBLE =>
            DoubleColumn(x, values.map(_.asInstanceOf[Double]).toArray, null)
          case _ =>
            val bytes = values.map(_.asInstanceOf[Seq[Byte]])
            BinaryColumn(x, bytes.scanLeft(0)(_ + _.size).toArray, bytes.flatten.toArray, null)
      // The id of a row is its place in the sort order
      val ids = LongColumn(schema.field("id").get, order.map(_.toLong).toArray, null)
      val w   = Parquet.newDatasetBatchWriter(newRoot().path, schema, byX)
      w.write(ColumnBatch(n, IndexedSeq(ids, vector)))
      w.close()
      val f = Parquet.open(w.writtenFiles.head.path)
      try
        (
          c,
          f.readBatches().flatMap(_.columns(0).asInstanceOf[LongColumn].values.take(n)).toSeq
        ) shouldBe (c, (0 until n).map(_.toLong))
        val rg = f.rowGroups.head
        rg.sortingColumns shouldBe IndexedSeq(SortingColumn(1, false, false))
        // Statistics follow the same order
        val stats = rg.columns(1).statistics.get
        (c, stats.min.isDefined, stats.max.isDefined) shouldBe (c, true, true)
      finally
        f.close()
    }
  }

  test("reject every type without a defined order as a sort key") {
    import LogicalType.*
    val logical: Seq[Option[LogicalType]] =
      None +: (
        Seq(String, Map, List, Enum, Decimal(0, 4), Date, Unknown, Json, Bson, Uuid, Float16) ++
          Seq(Interval, MapKeyValue, Variant, Geometry(None), Geography(None, None), Other(99)) ++
          TimeUnit.values.toSeq.flatMap(u => Seq(Time(true, u), Timestamp(true, u))) ++
          Seq(8, 16, 32, 64).flatMap(n => Seq(Integer(n, true), Integer(n, false)))
      ).map(Some(_))
    val accepted = sortable.map(_._1).toSet
    val all      =
      for
        p <- PhysicalType.values.toSeq
        // The schema builder takes no INT96 column
        if p != PhysicalType.INT96
        n <-
          if p == PhysicalType.FIXED_LEN_BYTE_ARRAY then
            Seq(2, 12, 16)
          else
            Seq(0)
        l <- logical
      yield (p, l, n): TypeCase
    accepted.diff(all.toSet) shouldBe Set.empty
    val root = newRoot()
    all
      .filterNot(accepted.contains)
      .foreach { c =>
        val e = intercept[IllegalArgumentException] {
          Parquet.newDatasetBatchWriter(root.path, schemaOf(c), byX).abort()
        }
        e.getMessage shouldContain "no defined sort order"
      }
    FileSystem.list(root) shouldBe Seq.empty
  }

  test("reject an INT96 sort key from a file's schema") {
    def element(name: String, p: Option[PhysicalType], children: Option[Int]) = SchemaElement(
      name,
      p,
      None,
      p.map(_ => Repetition.OPTIONAL),
      children,
      None,
      None
    )
    val schema = ParquetSchema.fromElements(
      IndexedSeq(element("root", None, Some(1)), element("x", Some(PhysicalType.INT96), None))
    )
    val e = intercept[IllegalArgumentException] {
      Parquet.newDatasetBatchWriter(newRoot().path, schema, byX).abort()
    }
    e.getMessage shouldContain "no defined sort order"
  }

  test("keep existing files when an overwrite has a sort key without a defined order") {
    val root = newRoot()
    Parquet.writeDataset(root.path, sales, byDt)
    val schema = schemaOf(
      (PhysicalType.FIXED_LEN_BYTE_ARRAY, Some(LogicalType.Timestamp(true, TimeUnit.NANOS)), 12)
    )
    val e = intercept[IllegalArgumentException] {
      Parquet
        .newDatasetBatchWriter(root.path, schema, byX.withMode(ParquetWriteMode.Overwrite))
        .abort()
    }
    e.getMessage shouldContain "FIXED_LEN_BYTE_ARRAY(12)"
    FileSystem.exists(root / "_SUCCESS") shouldBe true
    val ds = Parquet.dataset(root.path)
    try ds.readAs[Sale]().size shouldBe 60
    finally ds.close()
  }

  test("reject a row that doesn't fit when it is written") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT64)
      .required("name", ParquetType.STRING)
      .build()
    val w = Parquet.newDatasetRecordWriter(
      root.path,
      schema,
      ParquetDatasetWriteOptions.default.withSortBy("id")
    )
    w.write(Map("id" -> 2L, "name" -> "b"))
    intercept[ParquetException] {
      w.write(Map("id" -> 1L))
    }
    w.write(Map("id" -> 1L, "name" -> "a"))
    w.close()
    fileRows(w.writtenFiles).flatMap(_._2.map(_("name"))) shouldBe Seq("a", "b")
  }

end DatasetSortTest
