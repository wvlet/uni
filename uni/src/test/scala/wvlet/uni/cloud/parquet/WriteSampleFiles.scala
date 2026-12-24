package wvlet.uni.cloud.parquet

import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.cloud.parquet.format.CompressionCodec

/**
  * Writes sample files for checking the writer against another reader. Run by
  * `uni/scripts/check-writer-with-duckdb.sh`, which compares every value with what DuckDB reads,
  * and read by `uni/scripts/check-writer-with-pyarrow.py`:
  *
  * {{{
  * ./sbt "uniJVM/Test/runMain wvlet.uni.cloud.parquet.WriteSampleFiles target/parquet-samples"
  * }}}
  */
case class DeltaSample(id: Long, name: String, at: java.time.Instant, part: String)
    derives wvlet.uni.weaver.Weaver

case class IcebergTransformSample(
    id: Long,
    n: Int,
    name: Option[String],
    at: Option[java.time.Instant],
    day: java.time.LocalDate,
    `event-date`: java.time.LocalDate
) derives wvlet.uni.weaver.Weaver

object WriteSampleFiles:
  /**
    * An Iceberg table for each partition transform: rows around 1970 and today with nulls, in two
    * commits, then an update that moves rows to other partitions
    */
  private def writeIcebergTransforms(root: String => String): Unit =
    import wvlet.uni.cloud.iceberg.Iceberg
    import wvlet.uni.cloud.iceberg.IcebergCompactionOptions
    import wvlet.uni.cloud.iceberg.IcebergTransform.*
    val rows = (0 until 240).map { i =>
      val epoch =
        if i % 2 == 0 then
          java.time.Instant.EPOCH
        else
          java.time.Instant.parse("2026-11-20T00:00:00Z")
      val at = epoch.plusMillis((i - 120) * 7000001L)
      IcebergTransformSample(
        i - 120L,
        i * 3 - 360,
        Option.when(i % 10 != 0)(
          s"${Seq("a", "\u3042\u3044", "\ud83d\ude00x", "b/=")(i % 4)}-${i % 7}"
        ),
        Option.when(i % 15 != 0)(at),
        java
          .time
          .LocalDate
          .ofEpochDay(Math.floorDiv(at.getEpochSecond, 86400L) + (i % 5) * 200 - 400),
        java.time.LocalDate.of(2026, 1 + i                          % 3, 1)
      )
    }
    for (column, t) <- Seq(
        "at"   -> Year,
        "at"   -> Month,
        "at"   -> Day,
        "at"   -> Hour,
        "day"  -> Year,
        "day"  -> Month,
        "day"  -> Day,
        "id"   -> Truncate(50),
        "n"    -> Truncate(100),
        "name" -> Truncate(2),
        "id"   -> Bucket(4),
        // Avro doesn't allow this name, so manifests hold it sanitized
        "event-date" -> Month
      )
    do
      val table = root(s"iceberg-${column}-${t.name.takeWhile(_ != '[')}")
      wvlet.uni.io.FileSystem.deleteRecursively(IOPath.parse(table))
      val options = ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Iceberg)
      Parquet.writeDataset(table, rows.take(120), options.withPartitionTransform(column, t))
      Parquet.writeDataset(table, rows.drop(120), options.withMode(ParquetWriteMode.Append))
      Iceberg.updateRows[IcebergTransformSample](table, ParquetFilter.col("id") >= 100L)(r =>
        r.copy(
          id = r.id + 1000,
          n = r.n - 5000,
          name = r.name.map("z" + _),
          at = r.at.map(_.minusSeconds(86400L * 500)),
          day = r.day.plusDays(1000)
        )
      )
    end for

    // Files of an unpartitioned spec, moved by a compaction to a spec added as other engines do
    for (columnId, column, t) <- Seq((4, "at", Day), (3, "name", Truncate(2)), (1, "id", Bucket(4)))
    do
      val table = root(s"iceberg-${column}-${t.name.takeWhile(_ != '[')}-repartitioned")
      wvlet.uni.io.FileSystem.deleteRecursively(IOPath.parse(table))
      val options = ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Iceberg)
      Parquet.writeDataset(table, rows, options)
      val metadata = IOPath.parse(s"${table}/metadata/v1.metadata.json")
      val json     = wvlet.uni.io.FileSystem.readString(metadata)
      val field    =
        s"""{"name":"p","transform":"${t.name}","source-id":${columnId},"field-id":1000}"""
      wvlet
        .uni
        .io
        .FileSystem
        .writeString(
          metadata,
          json
            .replace("\"default-spec-id\":0", "\"default-spec-id\":1")
            .replace(
              "\"partition-specs\":[",
              s""""partition-specs":[{"spec-id":1,"fields":[${field}]},"""
            )
            .replace("\"last-partition-id\":999", "\"last-partition-id\":1000")
        )
      Iceberg.compactTable(table, IcebergCompactionOptions.default.withRepartitioning(true))

  end writeIcebergTransforms

  def main(args: Array[String]): Unit =
    FileSystemInit.init()
    val dir    = IOPath.parse(args.headOption.getOrElse("target/parquet-samples"))
    val orders = (0 until 300).map(Order.sample)
    wvlet.uni.io.FileSystem.createDirectory(dir)
    def out(name: String) = (dir / name).toString

    Parquet.write(out("orders.parquet"), orders)
    for codec <- Seq(
        CompressionCodec.UNCOMPRESSED,
        CompressionCodec.LZ4_RAW,
        CompressionCodec.ZSTD,
        CompressionCodec.GZIP
      )
    do
      Parquet.write(
        out(s"orders-${codec.toString.toLowerCase}.parquet"),
        orders,
        ParquetWriteOptions.default.withCompression(codec)
      )
    TypeSamples
      .codecs
      .foreach { codec =>
        Parquet.write(
          out(s"orders-${codec.toString.toLowerCase}-nodict.parquet"),
          orders,
          ParquetWriteOptions.default.withCompression(codec).noDictionary()
        )
      }
    Parquet.write(
      out("orders-plain.parquet"),
      orders,
      ParquetWriteOptions.default.noDictionary().withPageSize(512).withRowGroupSize(8 * 1024)
    )
    // Many distinct strings: the name column falls back from dictionary to PLAIN
    Parquet.write(
      out("fallback.parquet"),
      (0 until 20000).map(i => Simple(i, Some(s"distinct-value-${i}"))),
      ParquetWriteOptions.default.withDictionaryPageSize(4096).withRowGroupSize(64 * 1024)
    )

    val schema = ParquetSchema
      .builder("record")
      .required("id", ParquetType.INT64)
      .optional("name", ParquetType.STRING)
      .optional("ts", ParquetType.TIMESTAMP_MILLIS)
      .optional("day", ParquetType.DATE)
      .optional("price", ParquetType.decimal(9, 2))
      .optional("doc", ParquetType.JSON)
      .build()
    val w = Parquet.newRecordWriter(out("records.parquet"), schema)
    try
      w.write(
        Map(
          "id"    -> 1,
          "name"  -> "aina",
          "ts"    -> "2026-02-03T04:05:06.789Z",
          "day"   -> "2026-01-31",
          "price" -> "12.34",
          "doc"   -> Map("a" -> 1)
        )
      )
      w.write("""{"id": 2, "name": "leo", "price": -0.5}""")
      w.write(Seq(3, null, null, null, null, null))
      w.write("""[4, "x", 0, "1970-01-02", 1, "[1,2]"]""")
    finally
      w.close()
    TypeSamples.write(dir)

    // A Delta table of three versions: create, append, and replace the `jp` partition
    val delta = out("delta-events")
    wvlet.uni.io.FileSystem.deleteRecursively(IOPath.parse(delta))
    val asDelta = ParquetDatasetWriteOptions
      .default
      .withTableFormat(ParquetTableFormat.Delta)
      .withPartitionBy("part")
    def events(ids: Range, part: Int => String) = ids.map(i =>
      DeltaSample(
        i,
        s"n${i}",
        java.time.Instant.ofEpochSecond(1_700_000_000L + i, 123_456_000L),
        part(i)
      )
    )
    Parquet.writeDataset(
      delta,
      events(
        0 until 100,
        i =>
          if i % 2 == 0 then
            "jp"
          else
            "a:b %c é"
      ),
      asDelta
    )
    Parquet.writeDataset(
      delta,
      events(100 until 150, _ => "us"),
      asDelta.withMode(ParquetWriteMode.Append)
    )
    Parquet.writeDataset(
      delta,
      events(200 until 210, _ => "jp"),
      asDelta.withMode(ParquetWriteMode.OverwritePartitions)
    )

    writeIcebergTransforms(out)

    // A Delta table of 12 versions, so the writer checkpoints version 10. The commits up to it are
    // deleted, so readers must start from the checkpoint: 50 `us` rows, `jp` replaced by 5 rows in
    // version 10, and 10 `kr` rows in version 11.
    val checkpointed = out("delta-checkpoint")
    wvlet.uni.io.FileSystem.deleteRecursively(IOPath.parse(checkpointed))
    def jpOrUs(i: Int): String =
      if i % 2 == 0 then
        "jp"
      else
        "us"
    Parquet.writeDataset(checkpointed, events(0 until 10, jpOrUs), asDelta)
    (1 to 9).foreach(v =>
      Parquet.writeDataset(
        checkpointed,
        events(v * 10 until v * 10 + 10, jpOrUs),
        asDelta.withMode(ParquetWriteMode.Append)
      )
    )
    Parquet.writeDataset(
      checkpointed,
      events(200 until 205, _ => "jp"),
      asDelta.withMode(ParquetWriteMode.OverwritePartitions)
    )
    Parquet.writeDataset(
      checkpointed,
      events(300 until 310, _ => "kr"),
      asDelta.withMode(ParquetWriteMode.Append)
    )
    (0 to 10).foreach(v =>
      wvlet
        .uni
        .io
        .FileSystem
        .delete(
          IOPath.parse(
            s"${checkpointed}/_delta_log/${wvlet.uni.cloud.delta.DeltaWrite.commitName(v)}"
          )
        )
    )
    println(s"Wrote sample files to ${dir}")

  end main

end WriteSampleFiles
