# Read Delta tables that have deletion vectors

## Goals

- `Parquet.dataset` and `UnityCatalog.dataset` read Delta tables whose protocol lists `deletionVectors`, and return only the live rows. Today they fail with "doesn't support: deletionVectors".
- Databricks turns deletion vectors on by default, so today most of its Delta tables can't be read without UniForm. Uni can already append to and overwrite these tables, but can't read back what it wrote.

## Background

- A deletion vector (DV) is a roaring bitmap of row positions in one data file. DELETE, UPDATE, and MERGE keep the data file and commit an `add` for the same path with a new DV descriptor.
- A descriptor stores the bitmap in one of three ways: `i` inline in the log (Z85 text), `u` in a file under the table root whose name comes from a UUID, or `p` in a file at an absolute URI (shallow clones use this).
- A DV file starts with a version byte. Each vector in it is a big-endian length, a magic number and bitmap, and a CRC-32. Iceberg v3's `deletion-vector-v1` blob has the same layout and the same magic. An inline DV is the magic and bitmap alone, with no length or checksum.
- `ParquetDataset` already drops deleted row positions for Iceberg (`rowDeletes`), on the sync, async, and row-group paths, before row filters, and when only partition columns are selected. The Delta reader doesn't use the `stats` in the log, so there are no stale row counts to correct. `ParquetDataset` has no row limit or count shortcut of its own.
- `DeltaLog.replay` already keys live files by path and DV, and keeps the descriptor (#1359).

## Design

Lane: Standard. Uni starts accepting tables it refuses today, and a mistake would return deleted rows without an error.

User flow:

- A user opens a Databricks or Spark table with `Parquet.dataset(root)`, `datasetAsync`, `UnityCatalog.dataset(name)`, or `openDataset` in TypeScript. No option is needed.
- Every read (rows, case classes, batches, filters, column selection) returns the rows Spark returns, and in Scala `withVersion` does so for older versions. The TypeScript API has no version option, and this change adds none.
- If a DV can't be read or doesn't match its descriptor, opening the dataset fails, and the error names the data file, or the DV file when that can't be fetched. Uni never falls back to returning the deleted rows.
- `ParquetTableFormat.Files` still reads the raw files, deleted rows included. DV files sit next to them, so it needs `withFileExtension(".parquet")`.

Decisions:

- **Reuse Iceberg's path.** The Delta reader decodes each DV into sorted positions and passes them to the dataset as `rowDeletes`. The bitmap decoder is shared, so its limits on hostile input apply to both formats. The new code is the descriptor, Z85, the version byte, and an entry point for inline vectors, which have no length or checksum.
- **Load DVs when the dataset opens**, after the log and before the dataset is returned, as Iceberg does. Each DV file is fetched once even when it holds vectors for many data files, with `withPrefetch` fetches at a time.
- **Exact cardinality.** The number of positions must equal the descriptor's `cardinality`, as Spark checks. The magic, the checksum, and `sizeInBytes` must match too. Z85 works in 4-byte groups, so inline text decodes to `sizeInBytes` rounded up, and the padding is cut.
- **Untrusted input.** DV paths follow the rules for data file paths: no `.` or `..` segments, and the same bucket or file system as the table. Unknown storage types fail by name.
- **A limit on deleted rows.** A few KB of runs can expand to billions of positions, and `cardinality` comes from the same log. So the sum of the table's cardinalities is checked before anything is decoded, and more than 268 million (2 GiB of positions, the size of the reader's default limit per column) fails with an error that suggests `OPTIMIZE` or `REORG TABLE ... APPLY (PURGE)`. A position at or past the file's `numRecords` also fails. The protocol requires `numRecords` on these files; when the log lacks it, this last check is skipped.
- **Only the documented bitmap format.** The protocol's inline JSON example uses an older magic (1681511376) than the one its format section specifies (1681511377). Uni reads the specified one, which is what Spark 4.3 with Delta 4.5 writes, and refuses the older one with an error.
- **One live entry per data file.** The protocol forbids a file that is live twice, with two DVs or with and without one. Such a log fails, because the deleted rows would be ambiguous. The check compares resolved paths, since `s3a://b/t/x` and `x` can be the same file, and it runs only for reads.
- **Still refused, by name:** column mapping, v2 checkpoints, and every other reader feature Uni doesn't know.
- **Writes don't change.** Uni still writes no DVs.
- **Tests:** a small Spark-written table with real DELETEs as a fixture on JVM, JS, and Native; hand-written inline and absolute-path descriptors; hostile descriptors and files; a Unity Catalog read; and a fuzz target for the Delta framing.
- **Validation outside CI**, with results in the PR: delta-spark writes tables with DELETE, UPDATE, and MERGE, partitions, checkpoints, many row groups, and a shallow clone. Uni's rows are compared with Spark's at every version.
- **Docs:** the pages that say these tables can't be read, the design rules, and the uni plugin skill with a version bump.

Known limit, the same as Iceberg's: positions take 8 bytes per deleted row, for the whole table, even when a filter then selects few files. The limit above is new for Delta; Iceberg reads don't change.

## Alternatives and Why Not?

- **Fetch DVs only for the files a filter selects.** It saves requests and memory on large tables, but each read path would need a fetch step. It can follow for Delta and Iceberg together.
- **Keep bitmaps compressed and test each row.** It uses less memory, but changes the code Iceberg reads share. It fits in the same follow-up.
- **Skip the cardinality check, as the bitmap has its own checksum.** Inline DVs have no checksum, and a wrong vector returns wrong rows without an error.
