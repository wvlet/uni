---
description: Read and write Delta Lake tables in pure Scala on the JVM, Scala.js, and Scala Native, from a local folder, S3, GCS, or Azure Blob, with time travel, typed partitions, and atomic commits.
---

# Delta Lake tables

`Parquet.dataset` in `wvlet.uni.cloud.parquet` reads [Delta Lake](https://delta.io/) tables from a
local folder or from S3, R2, MinIO, GCS, or Azure Blob, and `Parquet.writeDataset` creates and
appends to them, with no Spark, Hadoop, or delta-kernel dependency. Spark, delta-rs, and DuckDB
read the tables Uni writes, and Uni reads theirs. On Scala.js, including browsers, use
`Parquet.datasetAsync` and `writeDatasetAsync`, as for any
[dataset](./parquet#reading-a-dataset-of-files).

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
- **Deletion vectors** are applied: rows that Spark or Databricks deleted without rewriting their
  file are left out, before any filter. Databricks turns deletion vectors on by default. The vectors
  load when the dataset opens. If one is missing, damaged, or doesn't match the log, the open fails,
  so deleted rows never come back.
- **Partition folders.** Opening a folder such as `events/dt=2026-11-20/` of a table fails and names
  the table's root, since only the log there tells which files are live. Read the root with a filter
  on the partition column instead. When the credentials can't list the root's `_delta_log/`, the
  folder reads as plain files, with a warning.
- **Columns** are those of the table's schema in the log, followed by the partition columns. A
  column that a file lacks reads as null. Tables with column mapping, by name or by ID, read under
  their current names, so renamed and dropped columns need no rewrite.
- **Skipped files.** A filter skips files by the statistics in the log before it opens them. They
  cover top-level integer, string, date, and timestamp columns, and null counts of every type.
- **Versions.** `withVersion(n)` reads version `n` while the log still holds every commit up to
  it, or a checkpoint at or before it and the commits from there to `n`. Otherwise the error names the readable range.
- **Damaged checkpoints.** The page checksums (CRCs) of checkpoint files are always checked, by reads
  and writes. If one doesn't match, the call fails with a `ParquetException` that names the file,
  since damage there would change which data files belong to the table.
- **Format.** `withTableFormat(ParquetTableFormat.Files)` reads every Parquet file under a table
  root as plain files, deleted rows included. If the table has `deletion_vector_*.bin` files, add
  `withFileExtension(".parquet")` to skip them. `withVersion` and `ParquetTableFormat.Delta` need
  the table's root, not a glob or a list of files.

## Writing a table

`withTableFormat(ParquetTableFormat.Delta)` writes a Delta table. The first write to an empty folder
creates version 0, and each later write adds one version:

```scala
import wvlet.uni.cloud.parquet.{Parquet, ParquetDatasetWriteOptions, ParquetTableFormat, ParquetWriteMode}
import wvlet.uni.weaver.Weaver

case class Event(id: Long, name: String, country: String) derives Weaver

val asDelta = ParquetDatasetWriteOptions
  .default
  .withTableFormat(ParquetTableFormat.Delta)
  .withPartitionBy("country")

Parquet.writeDataset("/tmp/events", Seq(Event(1, "signup", "JP")), asDelta)
Parquet.writeDataset(
  "/tmp/events",
  Seq(Event(2, "login", "US")),
  asDelta.withMode(ParquetWriteMode.Append)
)
```

- **Modes.** `ErrorIfExists` (the default) only creates a table. `Append` adds files.
  `Overwrite` replaces every row, and `OverwritePartitions` replaces the partitions the write
  touches. Replaced files stay in storage, so `withVersion` still reads older versions. Every
  mode creates the table on an empty folder. The default `Auto` format writes to a
  Delta table it finds at the root.
- **Commits.** A write commits by creating the next `_delta_log/` version only if it doesn't exist
  yet: an atomic create on S3, GCS, and Azure, and a hard link on a local disk. An append that
  loses the race to another writer commits after it, in up to four attempts, unless the other writer
  changed the table's schema or protocol. An `Overwrite` fails if another writer added
  or removed any file meanwhile, and `OverwritePartitions` if that was in a partition it replaces;
  the written files are deleted, and the write changes nothing in the table.
- **S3-compatible stores** such as MinIO or R2 may ignore the conditional create, and two writers
  could then overwrite each other's commits. A write to an S3 store with an endpoint fails unless
  you set `S3Config.withConditionalWrites(true)` for an endpoint that honors `If-None-Match`.
- **Schema.** The rows must have the table's columns and types (names match case-insensitively),
  and an optional value can't go into a NOT NULL column. The schema never changes.
- **Partitions** are `string`, `integer`, `long`, and `date` columns. A write to an existing table
  uses the table's partition columns.
- **Statistics.** Each file records its row count, the null counts of its top-level primitive
  columns, and the minimums and maximums of those that are integers, floating-point numbers,
  strings, dates, or timestamps with a time zone. Engines use them to skip files.
- **Table properties.** `withTableProperties` sets the properties of a new table. Of the `delta.*`
  properties, only `delta.appendOnly` is accepted, which refuses later overwrites.
- **Features.** Uni writes tables whose protocol needs only `appendOnly`, `invariants` (with none
  set), `timestampNtz`, `typeWidening`, `vacuumProtocolCheck`, or `deletionVectors`. Uni writes
  no deletion vectors, and an overwrite removes files together with theirs. Other features fail
  before any file is written, and the error names them: CHECK constraints, generated and identity
  columns, change data feed, column mapping, row tracking, clustering, UniForm, and
  catalog-managed commits.
- **Checkpoints.** Every `delta.checkpointInterval` commits (10 unless the table sets it), the write
  also adds a checkpoint, `_delta_log/{version}.checkpoint.parquet`, and updates
  `_delta_log/_last_checkpoint`. Later loads by Uni, Spark, delta-rs, and DuckDB start from the
  checkpoint instead of replaying every commit. If writing the checkpoint fails, the write still
  succeeds and Uni logs a warning; the next interval tries again. Uni doesn't delete old log files.

## What is not supported

- **Writing to a table with column mapping or v2 checkpoints** fails before any file is written, and
  the error names the feature. Reads support both, including checkpoints with sidecar files.
- **More than 268 million deleted rows** in one table's deletion vectors fail when the dataset
  opens. Rewrite the files with Spark's `OPTIMIZE` or `REORG TABLE ... APPLY (PURGE)` first. The
  positions of a table's deleted rows take 8 bytes of memory each.
- **Schema changes, deletes, updates, and vacuum** are not written. Use Spark or delta-rs.
- **Delta UniForm.** A root with both `_delta_log/` and Iceberg metadata reads as Delta.

To find and read Delta tables that Unity Catalog governs, with the credentials it vends, see
[Unity Catalog](./unity-catalog).
