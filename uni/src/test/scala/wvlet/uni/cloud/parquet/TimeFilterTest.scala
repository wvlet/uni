package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.ParquetFilter.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

import java.io.ByteArrayOutputStream
import java.time.LocalTime

/** Filters on TIME columns, and TIME partition columns */
class TimeFilterTest extends UniTest:
  FileSystemInit.init()

  private val timeTypes = Seq(
    ParquetType.TIME_MILLIS -> 1000000L,
    ParquetType.TIME_MICROS -> 1000L,
    ParquetType.TIME_NANOS  -> 1L
  )

  // Every 30 seconds of a day, with a null every 7 rows
  private val times: IndexedSeq[Option[LocalTime]] = (0 until 2880).map(i =>
    Option.when(i % 7 != 0)(LocalTime.ofNanoOfDay(i * 30000L * 1000000L))
  )

  private def write(tpe: ParquetType): Array[Byte] =
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT32)
      .optional("t", tpe)
      .build()
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(
      out,
      schema,
      ParquetWriteOptions.default.withRowGroupSize(2 * 1024).withPageSize(1024)
    )
    try times
        .zipWithIndex
        .foreach { (t, i) =>
          w.write(Seq(i, t.orNull))
        }
    finally w.close()
    out.toByteArray

  test("compare TIME columns exactly in every unit") {
    for (tpe, nanosPerUnit) <- timeTypes do
      val file = Parquet.open(write(tpe))
      try
        def ids(f: ParquetFilter): Seq[Int] =
          file
            .readRows(ParquetReadOptions.default.withFilter(f))
            .map(_("id").asInstanceOf[Int])
            .toSeq
        def expected(p: LocalTime => Boolean): Seq[Int] = times
          .zipWithIndex
          .collect {
            case (Some(t), i) if p(t) =>
              i
          }
        val noon = LocalTime.of(12, 0, 30)
        // Below every unit but NANOS, so it lies between two values of the others
        val literals = Seq(LocalTime.MIDNIGHT, noon, noon.plusNanos(1), LocalTime.MAX)
        for x <- literals do
          (tpe, x, ids(col("t") === x)) shouldBe (tpe, x, expected(_ == x))
          (tpe, x, ids(col("t") < x)) shouldBe (tpe, x, expected(_.isBefore(x)))
          (tpe, x, ids(col("t") <= x)) shouldBe (tpe, x, expected(!_.isAfter(x)))
          (tpe, x, ids(col("t") > x)) shouldBe (tpe, x, expected(_.isAfter(x)))
          (tpe, x, ids(col("t") >= x)) shouldBe (tpe, x, expected(!_.isBefore(x)))
        ids(col("t") === "12:00:30") shouldBe expected(_ == noon)

        val hint = ParquetReadOptions.default.withRowGroupFilter(col("t") < LocalTime.of(0, 10))
        (file.numRowGroups > 2) shouldBe true
        file.selectRowGroups(hint) shouldBe Seq(0)
        file.columnStatistics("t").max shouldBe times.flatten.maxByOption(_.toNanoOfDay)
        nanosPerUnit shouldBe
          LogicalValues.nanosPerUnit(
            tpe
              .logicalType
              .collect { case format.LogicalType.Time(_, u) =>
                u
              }
              .get
          )
      finally
        file.close()
      end try
  }

  test("reject literals that are not a time of day") {
    val file = Parquet.open(write(ParquetType.TIME_MICROS))
    try
      for bad <- Seq[Any]("25:00", "noon", 5, java.time.LocalDate.of(2026, 11, 20)) do
        intercept[IllegalArgumentException] {
          file.readRows(ParquetReadOptions.default.withFilter(col("t") === bad)).toSeq
        }.getMessage shouldContain "LocalTime"
    finally file.close()
  }

  test("ignore TIME bounds outside one day") {
    val order = ParquetFilter.TimeOfDayOrder(format.PhysicalType.INT32, format.TimeUnit.MILLIS)
    def le(v: Int): Array[Byte] = Array.tabulate(4)(i => (v >>> (8 * i)).toByte)
    order.decode(le(86399999)) shouldBe Some(86399999L)
    order.decode(le(86400000)) shouldBe None
    order.decode(le(-1)) shouldBe None
  }

  // ---- Partitions ----

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): IOPath =
    if FileSystem.isBrowser then
      skip("Dataset writers use local directories, which browsers don't have")
    val root = FileSystem.createTempDirectory("uni-parquet-time-partition")
    dirs = root :: dirs
    root

  private def writeDataset(root: IOPath, tpe: ParquetType, slots: Seq[Any]): Seq[WrittenFile] =
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT32)
      .optional("slot", tpe)
      .build()
    val w = Parquet.newDatasetRecordWriter(
      root.path,
      schema,
      ParquetDatasetWriteOptions.default.withPartitionBy("slot")
    )
    try slots
        .zipWithIndex
        .foreach { (s, i) =>
          w.write(Seq(i, s))
        }
    finally w.close()
    w.writtenFiles

  test("write and read partitions by TIME") {
    val nine   = LocalTime.of(9, 0)
    val halves = LocalTime.of(9, 30, 15, 250000000)
    for (tpe, _) <- timeTypes do
      val root  = newRoot()
      val files = writeDataset(root, tpe, Seq(nine, halves, null, nine))
      files.map(_.partitions("slot")).toSet shouldBe Set(nine, halves, null)
      files.map(f => IOPath.parse(f.path).parent.get.fileName).toSet shouldBe
        Set("slot=09%3A00%3A00", "slot=09%3A30%3A15.250", "slot=__HIVE_DEFAULT_PARTITION__")

      def check(options: ParquetDatasetOptions): Unit =
        val ds = Parquet.dataset(root.path, options)
        try
          ds.partitionColumns.map(_.logicalType) shouldBe Seq(tpe.logicalType)
          val rows = ds.readRows().toSeq.sortBy(_("id").asInstanceOf[Int])
          rows.map(_("slot")) shouldBe Seq(nine, halves, null, nine)
          def read(f: ParquetFilter): (Int, Seq[Any]) =
            val o = ParquetReadOptions.default.withFilter(f)
            (ds.selectFiles(o).size, ds.readRows(o).map(_("id")).toSeq)
          read(col("slot") === nine)._2.toSet shouldBe Set(0, 3)
          read(col("slot") > nine) shouldBe (1, Seq(1))
          read(col("slot") > "09:00:00.000000001") shouldBe (1, Seq(1))
          read(col("slot").isNull) shouldBe (1, Seq(2))
          intercept[IllegalArgumentException](read(col("slot") === 9)).getMessage shouldContain
            "TIME"
        finally
          ds.close()
      check(ParquetDatasetOptions.default)
      check(
        ParquetDatasetOptions.default.withReadCommonMetadata(false).withPartitionType("slot", tpe)
      )
  }

  test("reject a partition value finer than its TIME unit") {
    val root = newRoot()
    writeDataset(root, ParquetType.TIME_MICROS, Seq(LocalTime.of(9, 0, 0, 1000)))
    val options = ParquetDatasetOptions
      .default
      .withReadCommonMetadata(false)
      .withPartitionType("slot", ParquetType.TIME_MILLIS)
    intercept[ParquetException] {
      val ds = Parquet.dataset(root.path, options)
      try ds.readRows().toSeq
      finally ds.close()
    }.getMessage shouldContain "TIME in MILLIS"
  }

  test("replace a TIME partition that another tool spelled differently") {
    val root   = newRoot()
    val schema = ParquetSchema.builder().required("id", ParquetType.INT32).build()
    // DuckDB writes the shortest fraction; others leave zero seconds out
    for (slot, i) <- Seq("09%3A30%3A15.25", "10%3A00", "11%3A00%3A00").zipWithIndex do
      val dir = root.resolve(s"slot=${slot}")
      FileSystem.createDirectory(dir)
      val out = ByteArrayOutputStream()
      val w   = Parquet.newRecordWriter(out, schema)
      try w.write(Seq(100 + i))
      finally w.close()
      FileSystem.writeBytes(dir.resolve("old.parquet"), out.toByteArray)
    val w = Parquet.newDatasetRecordWriter(
      root.path,
      ParquetSchema
        .builder()
        .required("id", ParquetType.INT32)
        .required("slot", ParquetType.TIME_MICROS)
        .build(),
      ParquetDatasetWriteOptions
        .default
        .withPartitionBy("slot")
        .withMode(ParquetWriteMode.OverwritePartitions)
    )
    try
      w.write(Seq(1, LocalTime.of(9, 30, 15, 250000000)))
      w.write(Seq(2, LocalTime.of(10, 0)))
    finally
      w.close()
    val ds = Parquet.dataset(
      root.path,
      ParquetDatasetOptions.default.withPartitionType("slot", ParquetType.TIME_MICROS)
    )
    try ds.readRows().map(_("id")).toSet shouldBe Set(1, 2, 102)
    finally ds.close()
  }

  test("partition batches by TIME") {
    val root   = newRoot()
    val schema = ParquetSchema
      .builder()
      .required("id", ParquetType.INT32)
      .required("slot", ParquetType.TIME_MICROS)
      .build()
    val w = Parquet.newDatasetBatchWriter(
      root.path,
      schema,
      ParquetDatasetWriteOptions.default.withPartitionBy("slot")
    )
    val t = LocalTime.of(23, 59)
    try w.write(
        ColumnBatch(
          2,
          IndexedSeq(
            ColumnVector.IntColumn(schema.fields(0), Array(1, 2), null),
            ColumnVector.LongColumn(schema.fields(1), Array(0L, t.toNanoOfDay / 1000L), null)
          )
        )
      )
    finally w.close()
    w.writtenFiles.map(_.partitions("slot")).toSet shouldBe Set(LocalTime.MIDNIGHT, t)
  }

  test("keep TIME partitions out of Iceberg tables") {
    val root = newRoot()
    val e    = intercept[ParquetException] {
      Parquet.newDatasetRecordWriter(
        root.path,
        ParquetSchema
          .builder()
          .required("id", ParquetType.INT32)
          .optional("slot", ParquetType.TIME_MICROS)
          .build(),
        ParquetDatasetWriteOptions
          .default
          .withTableFormat(ParquetTableFormat.Iceberg)
          .withPartitionBy("slot")
      )
    }
    e.getMessage shouldContain "slot"
  }

end TimeFilterTest
