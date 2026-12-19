---
description: Read Delta Lake tables in pure Scala on the JVM, Scala.js, and Scala Native, from a local folder, S3, GCS, or Azure Blob, with time travel and typed partitions.
---

# Delta Lake tables

`Parquet.dataset` in `wvlet.uni.cloud.parquet` reads [Delta Lake](https://delta.io/) tables from a
local folder or from S3, R2, MinIO, GCS, or Azure Blob, with no Spark, Hadoop, or delta-kernel
dependency. Uni reads Delta tables but doesn't write them. Write them with Spark, delta-rs, or
DuckDB, and read them from any Uni platform. On Scala.js, including browsers, use
`Parquet.datasetAsync` and `readAllAsync`, as for any [dataset](./parquet#reading-a-dataset-of-files).

A Delta table supports everything a dataset does: [filters](./parquet#filtering-rows), column
selection, and reading into case classes, maps, or column batches.

## Reading a table

A Delta Lake table is a folder of Parquet files plus a `_delta_log/` folder. The log records the
files of each table version. `Parquet.dataset` detects `_delta_log/` at the root and reads only the
table's live files, as Spark's `format("delta")` and DuckDB's `delta_scan` do:

```scala
import wvlet.uni.cloud.parquet.{Parquet, ParquetDatasetOptions, ParquetTableFormat}

val latest = Parquet.dataset("s3://my-bucket/events/") // the latest version
val v12 = Parquet.dataset(
  "s3://my-bucket/events/",
  ParquetDatasetOptions.default.withVersion(12)         // time travel
)
val rawFiles = Parquet.dataset(
  "s3://my-bucket/events/",
  ParquetDatasetOptions.default.withTableFormat(ParquetTableFormat.Files)
)
```

- **Partitions** come from the log, typed by the table schema. `string`, `byte`, `short`,
  `integer`, `long`, and `date` partition columns read as STRING, INT32, INT64, and DATE. To read a
  partition of another type, declare it as a string with
  `withPartitionType(key, ParquetType.STRING)`.
- **Versions.** `withVersion(n)` reads version `n` while the log still holds a checkpoint at or
  before it and every commit after it. Otherwise the error names the readable range.
- **Format.** `withTableFormat(ParquetTableFormat.Files)` reads every Parquet file under a table
  root as plain files. `withVersion` and `ParquetTableFormat.Delta` need the table's root, not a
  glob or a list of files.

## What is not supported

- **Writes.** Uni doesn't write Delta tables, and a write to a Delta root fails. To write a table
  that Uni and other engines share, use [Iceberg](./iceberg).
- **Deletion vectors, column mapping, and v2 checkpoints** fail when the dataset opens, and the
  error names the feature. Spark, delta-rs, and DuckDB read these tables.
- **Delta UniForm.** A root with both `_delta_log/` and Iceberg metadata reads as Delta.

To find and read Delta tables that Unity Catalog governs, with the credentials it vends, see
[Unity Catalog](./unity-catalog).
