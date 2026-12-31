---
description: Read, write, update, and compact Apache Iceberg tables in pure Scala, on local disks, S3, GCS, and Azure Blob, with no iceberg-java, Hadoop, or cloud SDK dependency.
---

# Iceberg tables

`wvlet.uni.cloud` reads [Apache Iceberg](https://iceberg.apache.org/) tables of format versions 1 to 3,
and writes versions 2 and 3, on a local disk or in S3, R2, MinIO, GCS, or Azure Blob. It builds on
Uni's [Parquet](./parquet) reader and writer and [object stores](./storage), so it brings in no
iceberg-java, Hadoop, Avro, or cloud SDK. Spark, Trino, DuckDB, and pyiceberg read the tables
that Uni writes, and Uni reads theirs.

Reads and appends go through `Parquet.dataset` and `Parquet.writeDataset`, so filters, case
classes, and column batches work as for any dataset. Row deletes and updates, compaction, and
schema changes are on `Iceberg` in `wvlet.uni.cloud.iceberg`.

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| Read tables (`Parquet.dataset`, `datasetAsync`) | Yes | Yes | Yes | Yes, async |
| Create, append, overwrite (`writeDataset`, `writeDatasetAsync`) | Yes | Yes | Yes | Yes, async |
| Delete, update, compact, alter, expire, rename, drop (`Iceberg`) | Yes | Yes | Yes | No |

By path, Uni commits to Hadoop tables, which keep `metadata/vN.metadata.json` and need no catalog.
For a table in an Iceberg REST catalog, read and commit through
[`IcebergRestCatalog`](./iceberg-rest). You can also read a table that another catalog, such as
Glue, Hive, or SQL, owns by passing the catalog's current metadata file. Commit to such a table
through its catalog, for example with Spark, Trino, Flink, or pyiceberg. See
[When to use another engine](#when-to-use-another-engine).

The examples below share this setup:

```scala
import wvlet.uni.cloud.parquet.{
  Parquet,
  ParquetDatasetOptions,
  ParquetDatasetWriteOptions,
  ParquetWriteMode
}
import wvlet.uni.weaver.Weaver
import java.time.LocalDate

case class Visit(id: Long, user: String, dt: LocalDate, country: String) derives Weaver

val day    = LocalDate.parse("2026-11-20")
val visits = Seq(Visit(1L, "aina", day, "JP"), Visit(2L, "leo", day, "US"))
```

## Reading Iceberg tables

`Parquet.dataset` detects a `metadata/` folder with `.metadata.json` files at the root. It reads
only the files of the current snapshot, with deletes applied, as Spark's `format("iceberg")` and
DuckDB's `iceberg_scan` do:

```scala
val icebergTable = Parquet.dataset("s3://my-bucket/warehouse/db/visits/")
val icebergSnapshot = Parquet.dataset(
  "s3://my-bucket/warehouse/db/visits/",
  ParquetDatasetOptions.default.withSnapshotId(4827129337210554812L) // time travel
)
// The metadata file that the catalog (Glue, REST, Hive) names as current
val catalogVersion = Parquet.dataset(
  "s3://my-bucket/warehouse/db/visits/metadata/00042-6c1b0a2e.metadata.json"
)
```

- **Which metadata file.** The reader starts from the version in `metadata/version-hint.text` and
  uses the newest `vN.metadata.json` from there on. Without a hint, it uses the newest
  `.metadata.json` file. The table's catalog decides which file is current. When that
  matters, pass the catalog's metadata file as the root, as above.
  A table can be read while another writer commits to it: the read sees the table before or after
  the commit.
- **Snapshots.** Three options choose another snapshot that the metadata still lists. Set only one:
  - `withSnapshotId(id)` reads the snapshot with this ID.
  - `withSnapshotAsOf(instant)` reads the snapshot that was current at this time, by the table's
    snapshot log, with the columns the table had then.
  - `withSnapshotRef("audit")` reads the snapshot that a branch or tag names. A branch reads with
    the table's current columns, and a tag with those of its snapshot.
- **Columns** and the fields of structs follow the table schema and match data files by Iceberg
  field ID. A renamed column or field reads under its new name from every file, a dropped one is
  hidden, and one that a file lacks reads as null, or as its `initial-default` in a format version 3
  table. A widened type, such as a decimal of a larger
  precision, applies to older files too.
- **Partitions.** An identity partition on a `string`, `int`, `long`, or `date` column becomes a
  partition column, so filters on it skip files. `ds.bucketCounts` and each file's `buckets` expose
  `bucket[N]` partitions, and `IcebergBucket.of(value, n)` computes the bucket of a value.
- **Format version 3** columns `variant`, `geometry`, and `geography` read as described in
  [Variant and geospatial columns](./parquet#variant-and-geospatial-columns).
- **Properties.** `ds.tableProperties` holds the table's properties.
- **Not supported.** Encrypted tables and data files that aren't Parquet fail when the dataset
  opens. Read encrypted tables with an engine built on iceberg-java, such as Spark, Trino, or Flink.

## Writing Iceberg tables

`withTableFormat(ParquetTableFormat.Iceberg)` writes the rows as an Iceberg table. The first write
creates the table, and each `Append` commits a new snapshot atomically:

```scala
import wvlet.uni.cloud.parquet.ParquetTableFormat

val asIceberg = ParquetDatasetWriteOptions
  .default
  .withTableFormat(ParquetTableFormat.Iceberg)
  .withPartitionBy("dt")

Parquet.writeDataset("s3://my-bucket/warehouse/visits/", visits, asIceberg) // creates the table
Parquet.writeDataset(
  "s3://my-bucket/warehouse/visits/",
  visits.take(1),
  asIceberg.withMode(ParquetWriteMode.Append) // adds a snapshot
)
```

- **Format versions.** New tables are format version 2. To create a version 3 table, or to upgrade
  a version 2 table in the commit, pass `withTableProperties(Map("format-version" -> "3"))`.
- **Concurrent writers.** Of two writers that commit at the same time, one wins. The other reloads
  the table and retries. Readers see either the old snapshot or the new one. A failed write keeps
  the previous snapshot. An `Overwrite` that retries also replaces the rows that the other writer
  added. To avoid that, [expect the snapshot you read](#writing-rows-made-from-the-table).
- **S3-compatible stores** such as MinIO or R2 may ignore the conditional create that a commit
  uses, and two writers could then overwrite each other's commits. By path, a write, a row change,
  or another table commit to an S3 store with an endpoint fails unless you set
  `S3Config.withConditionalWrites(true)` for an endpoint that honors `If-None-Match`. Tables in a
  [catalog](./iceberg-rest) don't need it, since the catalog commits them.
- **Modes.** `ErrorIfExists`, the default, creates the table and fails if one exists. `Append` adds
  a snapshot. `Overwrite` commits a snapshot that replaces every row. Both create the table when
  there is none. `OverwritePartitions` isn't supported. Under the default
  `ParquetTableFormat.Auto`, a write to a root that is already an Iceberg table goes to the table.
- **Schemas.** An append matches columns to the table's current schema by name. To add columns,
  call `Iceberg.alterTable` first. An `Overwrite` whose rows only lack some optional columns keeps
  the table schema, and those columns read as nulls. Add `withOverwriteSchema(true)` to give the
  table exactly the columns of the rows.
- **Partitions** from `withPartitionBy` are identity partitions on string, int, long, and date
  columns. `withPartitionTransform` adds [transforms](#partition-transforms) after them. An append
  without either uses the table's partition spec.
- **Properties.** `withTableProperties(Map(...))` sets table properties in the commit and keeps the
  others.

### Partition transforms

An Iceberg table can partition by a value computed from a column, such as the day of a timestamp.
Queries filter on the column itself, and engines skip the files whose partition can't match:

```scala
import wvlet.uni.cloud.iceberg.IcebergTransform

val byDay = ParquetDatasetWriteOptions
  .default
  .withTableFormat(ParquetTableFormat.Iceberg)
  .withPartitionTransform("time", IcebergTransform.Day)
  .withPartitionTransform("user", IcebergTransform.Bucket(16))
```

| Transform | Columns | Partition value |
|---|---|---|
| `Year`, `Month`, `Day` | date, timestamp | The year, month, or date, in UTC |
| `Hour` | timestamp | The hour, in UTC |
| `Bucket(n)` | string, int, long, date | One of `n` buckets of the value's hash. `withBucketBy(column, n)` is a shorthand |
| `Truncate(w)` | string, int, long | The first `w` characters, or the number rounded down to a multiple of `w` |

A column can have one partition field, identity or transform. Timestamps are in micros or nanos.

## Deleting rows (merge-on-read)

`Iceberg.deleteRows` deletes the rows that a filter matches without rewriting data files. It
commits one `delete` snapshot with delete files that name the removed rows, as DuckDB and Trino do:

```scala
import wvlet.uni.cloud.iceberg.Iceberg
import wvlet.uni.cloud.parquet.ParquetFilter

val deleted = Iceberg.deleteRows(
  "s3://my-bucket/warehouse/visits/",
  ParquetFilter.col("user") === "bot" && ParquetFilter.col("dt") === LocalDate.of(2026, 11, 20)
)
```

The call returns the number of deleted rows. When no row matches, it commits nothing. A format
version 3 table gets deletion vectors, and a version 2 table gets position-delete files. Time travel
to an earlier snapshot still shows the rows until `Iceberg.expireSnapshots` expires that snapshot. Readers
apply each delete file until [compaction](#compacting-tables) removes it.

## Updating rows (merge-on-read)

`Iceberg.updateRows` changes the rows that a filter matches without rewriting the data files that
hold them. One `overwrite` snapshot adds data files with the new rows and delete files for the old
ones:

```scala
val updated = Iceberg.updateRows(
  "s3://my-bucket/warehouse/visits/",
  ParquetFilter.col("user") === "bot"
)(row => row.updated("user", "masked"))

// The same update on case classes
val updatedVisits = Iceberg.updateRows[Visit](
  "s3://my-bucket/warehouse/visits/",
  ParquetFilter.col("user") === "bot"
)(visit => visit.copy(user = "masked"))
```

The function gets each matching row as a `Map[String, Any]`, or as a case class with a type
argument, and returns the new row. The new row must fit the table's current schema. A row whose
partition column changes moves to its new partition. The call returns the number of updated rows.
After a conflict with another writer, Uni can call the function again, so the function must have
no side effects.

## Replacing data files (copy-on-write)

To update or delete rows without leaving delete files, rewrite only the data files you change.
Read them with `ds.withFiles`, write the rows to keep, and commit with `withReplacedFiles`. One
snapshot removes the old files and adds the new ones:

```scala
val visitsRoot = "s3://my-bucket/warehouse/visits/"
val visitsDs   = Parquet.dataset(visitsRoot)
val touched    = visitsDs.files.filter(_.partitions("dt") == LocalDate.of(2026, 11, 20))
val kept       =
  try visitsDs.withFiles(touched).readAs[Visit]().filterNot(_.user == "bot").toSeq
  finally visitsDs.close()
Parquet.writeDataset(
  visitsRoot,
  kept,
  ParquetDatasetWriteOptions
    .default
    .withMode(ParquetWriteMode.Overwrite)
    .withReplacedFiles(touched.map(_.path))
)
```

Writing no rows only removes the files. If another writer removed one of the files while this write
ran, the commit fails.

## Writing rows made from the table

When you replace a table with rows made from the table itself, a row that another writer adds in the
meantime must not get lost. `withExpectedSnapshot` commits only while the table still has the
snapshot that you read:

```scala
import wvlet.uni.cloud.iceberg.IcebergSnapshotConflict

val source           = Parquet.dataset(visitsRoot)
val (rows, snapshot) =
  try (source.readAs[Visit]().filterNot(_.user == "bot").toSeq, source.snapshotId)
  finally source.close()
try
  Parquet.writeDataset(
    visitsRoot,
    rows,
    ParquetDatasetWriteOptions
      .default
      .withMode(ParquetWriteMode.Overwrite)
      .withExpectedSnapshot(snapshot)
  )
catch
  case e: IcebergSnapshotConflict =>
    println(s"The table changed: read it again and retry (${e.getMessage})")
```

- After an `IcebergSnapshotConflict`, nothing was committed and the files of the write are deleted.
- `ds.snapshotId` is `None` for a table without a snapshot. Expecting `None` fails once another
  writer commits the first one.
- A commit that adds no snapshot, such as a new table property, is no conflict.
- It works with every write mode, with `Iceberg.newFileCommit` (which keeps your files), and with
  tables in a [REST catalog](./iceberg-rest).

## Committing files written elsewhere

When several processes write the rows of one table, such as the tasks of a distributed query, let
each write its own Parquet files and commit them all in one snapshot. Open the commit first, because
the files need the table's field IDs, which are in its `schema`:

```scala skip
val c = Iceberg.newFileCommit(root, schema, options)
try
  // In each process, which gets c.root and c.schema:
  val path = "data/part-0.parquet"
  val w    = Parquet.newBatchWriter(s"${c.root}${path}", c.schema)
  w.writeAll(batches)
  w.close()
  val file = IcebergDataFile.of(path, w)
  // Then in the first one, with the files of all:
  c.commit(Seq(file))
finally c.close()
```

- `Parquet.newBatchWriter` writes to a local path. When the table is in an object store, pass it
  `store.newOutputStream(ObjectUri.parse(s"${c.root}${path}"))` instead of the path. `commit`
  doesn't check that the files exist.
- `options` takes the mode and table properties of a [dataset write](./parquet), so the commit
  can create the table, append to it, or replace its rows.
- An `IcebergDataFile` holds the file's path relative to the table's root, its size, and its column
  metrics. It has only numbers, strings, and bytes, so you can send it between processes.
- `commit` returns the snapshot ID. When another writer commits first, it retries as other writes
  do.
- Uni never deletes the files you commit. If `commit` throws `IcebergCommitUncertain`, the commit
  may have landed, so keep the files and ask again with `c.landed()`. After any other error, you can
  delete them, or call `commit` again. A second call never commits twice: if the first one landed,
  it returns that snapshot.
- The table can't be partitioned.

### Going on after a crash

`c.landed()` only knows the commits that `c` sent. If another process must be able to finish the
write, give the commit an ID and store it before you commit:

```scala skip
val c  = Iceberg.newFileCommit(root, schema, options)
val id = c.newCommitId("my-app.write-id", "load-2026-12-28")
// Store the files and the fields of `id`, then commit
c.commit(files, id)

// After a crash, in another process with the stored files and ID:
if Iceberg.findCommit(root, id).isEmpty then
  val next = Iceberg.newFileCommit(root, schema, options)
  next.commit(files, id)
```

- Look for the commit first. `newFileCommit` with a save mode that creates the table fails when the
  first process has created it.
- The table takes an ID once, even when two processes commit at the same time. The other one gets
  the snapshot ID of the first commit, and its manifests are deleted.
- The snapshot's `summary` keeps the ID under the key that you choose, so other tools can see it.
- `Iceberg.findCommit(root, id)` returns the snapshot ID of a commit that landed. For a table in a
  [REST catalog](./iceberg-rest), use `catalog.findCommit(tableId, id)`.
- Snapshot expiry limits how long an ID can be found. When a snapshot made since
  `newCommitId` has expired, it may have been this commit, so both methods throw
  `IcebergCommitUncertain` and add nothing. Check the table's rows then.
- After an error other than `IcebergCommitUncertain`, the commit isn't in the table. Delete the
  files only if no other process can still send it.
- A table that was dropped and made again under the same name refuses the ID.

## Reading data files directly

To read a table's files in parallel, you can open a data file with `Parquet.open` when
`ds.readsAsPlainFile(file)` is true. Read the other files with `ds.withFiles(Seq(file))`, which
applies their deletes and column mapping.

```scala skip
val ds = Parquet.dataset("warehouse/visits/")
val (plain, mapped) = ds.files.partition(ds.readsAsPlainFile)
```

## Compacting tables

`Iceberg.compactTable` rewrites the data files that deletes apply to, merges small files, and
removes the delete files that no data file needs. It commits one `replace` snapshot, and the rows
don't change:

```scala
import wvlet.uni.cloud.iceberg.IcebergCompactionOptions

val compacted = Iceberg.compactTable("s3://my-bucket/warehouse/visits/")
// IcebergCompaction(removedDataFiles, addedDataFiles, removedDeleteFiles, rows)

// Only the files of one day, cut at 128 MiB, without merging small files that have no deletes
Iceberg.compactTable(
  "s3://my-bucket/warehouse/visits/",
  IcebergCompactionOptions
    .default
    .withFilter(ParquetFilter.col("dt") === LocalDate.of(2026, 11, 20))
    .withTargetFileSize(128L * 1024 * 1024)
    .noFileMerging()
)
```

`IcebergCompactionOptions` also has `withMinDeleteRatio`, `withMinFileSize`, and
`withMinInputFiles`. Without `withTargetFileSize`, the target is the table's
`write.target-file-size-bytes`, or 512 MiB. The old files stay for time travel until
`Iceberg.expireSnapshots` deletes them.

In a table with a sort order, compaction sorts the rows of each partition that it rewrites. The new
files are sorted and cover consecutive key ranges, so filters on the sort columns skip more files
and row groups, and each file records the ID of the sort order. Up to 256 MiB of rows are sorted in
memory (`withMaxSortBytes`). A partition with more rows is sorted in parts, which are written as
temporary files next to the data files, merged, and deleted. `noSorting()` keeps the rows in the
order of the files read. Appends don't sort by the table's order. When Uni can't compute a sort
order, such as one on a nested field, compaction logs a warning and doesn't sort.

Each rewritten file keeps its partition spec and value. After another engine has changed the
table's partitioning, `withRepartitioning(true)` also rewrites every file of an older spec, whatever
its size, into the partitions of the current spec, so partition filters skip those files too.

Compaction checks the page checksums (CRCs) of the data files it rewrites. When one doesn't match,
the call fails with a `ParquetException` and commits nothing. Without this check, the damaged values
would be copied into a new file with valid checksums, and later reads couldn't detect the damage.
`withVerifyChecksums(false)` turns the check off for data files. `Iceberg.updateRows` and
`Iceberg.deleteRows` always check the pages they read. Parquet delete files are always checked, in
plain reads of the table too.

## Changing and dropping tables

```scala
import wvlet.uni.cloud.iceberg.IcebergTableChange
import wvlet.uni.cloud.parquet.{ParquetColumn, ParquetType}
import wvlet.uni.cloud.iceberg.IcebergTableChange.*
import wvlet.uni.cloud.parquet.format.Repetition

Iceberg.alterTable(
  visitsRoot,
  AddColumn(ParquetColumn("country", ParquetType.STRING, Repetition.OPTIONAL)),
  RenameColumn("item", "product"),
  WidenColumn("qty", ParquetType.INT64),
  SetProperty("owner", "data-team")
)
// Keep only the newest 5 snapshots, deleting the files only older ones reference
Iceberg.expireSnapshots(visitsRoot, retainLast = 5)
// Move a local table to another folder, keeping its current snapshot
Iceberg.renameTable("warehouse/visits", "warehouse/visits_2026")
Iceberg.dropTable(visitsRoot)
```

- `Iceberg.alterTable` applies the changes in order and commits them as one metadata version. It
  rewrites no data file. The changes are `AddColumn` for optional columns, `DropColumn`,
  `RenameColumn`, `WidenColumn`, `MakeOptional`, `SetProperty`, and `RemoveProperty`.
- Name a nested column by its path: `address.city`, `items.element.price` for a list of structs
  (or `items.price`), and `prices.value.amount` for a map. To add a field to a struct, pass its
  path: `AddColumn(column, parent = Some("address"))`. A new name in `RenameColumn` is the field's
  own name, not a path. Map keys can't change, and neither a partition column, a sort column, nor
  an identifier field can be dropped.
- `Iceberg.expireSnapshots` keeps the newest `retainLast` snapshots, the current one, and those
  that a branch or tag references. It then deletes the files that only the expired snapshots use.
  Other writers can go on during it: one that started before retries on the newest version. In the
  rare case that it can't tell whether its own commit landed, it fails and keeps its files.
- `Iceberg.renameTable` moves a local table and keeps only its current snapshot. It refuses object
  stores and tables with branches or tags other than `main`.
- `Iceberg.dropTable` deletes the table's metadata, then every file under the root.

## When to use another engine

[Apache Spark](https://spark.apache.org/), [Trino](https://trino.io/),
[Apache Flink](https://flink.apache.org/), and [pyiceberg](https://py.iceberg.apache.org/) build
on the Iceberg reference libraries and support every catalog, partition transform, and table
feature. They are good choices for tables a catalog owns, for large rewrites across a cluster, and
for encrypted tables. [DuckDB](https://duckdb.org/) queries Iceberg tables with SQL. Uni fits an
application, service, CLI, or browser page that reads or appends to a table from Scala, on any
platform, with no extra dependencies.

Uni doesn't support these:

- Commits by path to tables that a catalog owns (`NNNNN-<uuid>.metadata.json`). Commit through the
  catalog, with [`IcebergRestCatalog`](./iceberg-rest) if it speaks the Iceberg REST protocol.
- Commits to format version 1 tables.
- Writing `variant`, `geometry`, and `geography` columns. Uni reads them.
- Appends to tables with two partition fields on one column, or with a transform on a column type
  that [Partition transforms](#partition-transforms) doesn't list, such as `truncate` of a decimal.
  Uni reads and compacts such tables.
- `OverwritePartitions` and encrypted tables.
