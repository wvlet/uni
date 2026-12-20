# Delta Lake writer

## Goals

- Let `Parquet.writeDataset` / `newDatasetWriter` write Delta Lake tables with `ParquetTableFormat.Delta`. It should append, overwrite, and create the table when the folder is empty. Today the writer refuses Delta.
- Let `UnityCatalog` write external DELTA tables with the READ_WRITE credentials it vends. #1354 left them refused with "Uni has no Delta writer yet".
- Write only tables that other engines (Spark, Databricks, DuckDB, delta-rs) read back correctly. Refuse a table whose protocol asks a writer for more than Uni does.

## Background

- `DeltaLog` (`cloud/delta`) already plans and replays the log for reads: commits, checkpoints, the protocol check, and the Spark schema JSON. The writer reuses it to load the current version.
- The Iceberg file-table writer commits through `IcebergWrite.Step`, a small sync/async step machine (ListDir, Fetch, Put, Create, Delete). `Step.Create` is put-if-absent: `WriteMode.CreateNew` locally, and `ObjectStore.putIfAbsent` on S3 (`If-None-Match: *`), GCS (`ifGenerationMatch=0`), and Azure. A Delta commit is exactly that: create `_delta_log/{version:020d}.json` only if it is absent.
- `DatasetWriterCore` already writes Hive-style partition folders (`ParquetTableFormat.Files`), and Iceberg data files with column stats. Both stay unchanged; Delta becomes a third table mode of the same core.
- Delta keeps partition values in the log (`add.partitionValues`), not in the data files, and the folder names are only a convention.
- The Delta protocol gates writers by `minWriterVersion`, or by `writerFeatures` at version 7. A writer that ignores a feature it doesn't know (for example deletion vectors, CHECK constraints, generated columns, or catalog-managed commits) corrupts the table for other engines.

## Design

Lane: Standard. This is a new write path for a table format, and it touches UC write credentials.

User flow:

- A user writes rows to a folder with `.withTableFormat(ParquetTableFormat.Delta)`.
  - In an empty folder, the first write creates version 0.
  - Later writes use `withMode(Append)` or `withMode(Overwrite)`.
  - `ParquetTableFormat.Auto` on a folder that has `_delta_log/` now writes Delta, where today it refuses.
- When the write finishes, `ParquetDataset` (or Spark, or DuckDB) reads the new version.
  - A failed write leaves the table unchanged and deletes its own data files.
  - If a commit outcome can't be known (for example a network error after the put), the files stay and the error says so, as in the Iceberg writer.
- With UC, `uc.writeDataset("cat.sch.events", rows, options)` on an external DELTA table works like the PARQUET path from #1354:
  - The written schema is checked against the UC columns first.
  - UC's partition columns are used.
  - Credentials come only from READ_WRITE vending.
  - An empty external location gets version 0, built from the UC columns.

Commits:

- One commit per write: `_delta_log/{v+1:020d}.json` is created with put-if-absent.
  - Local file systems: the commit is written to a temp file in `_delta_log/`, then hard-linked to its name, which fails if the name exists. A crash then never leaves a partly written version, which no retry could replace. `Step.Create`'s create-then-write is fine for Iceberg's metadata files, but not for a Delta commit.
  - Trusted stores: AWS S3, GCS, and Azure. An S3 store with a custom endpoint (MinIO, Ceph, R2, other gateways) may ignore `If-None-Match: *` and silently overwrite a commit. A Delta commit to such a store fails unless the store opts in with `S3Config.withConditionalWrites` (the fake S3 in tests opts in). It holds `commitInfo`, the `add` actions, and for an overwrite the `remove` actions. Creating a table also writes `protocol` and `metaData` (a new id, `format: parquet`, the Spark `schemaString`, `partitionColumns`, and `configuration` from `withTableProperties`).
- `DeltaLog` gains what the writer needs: `Snapshot` keeps the protocol, the `metaData` action (id, configuration, schema with the column metadata), and each partition column's type. Replay also returns the actions of the commits after a given version, for the conflict checks. The protocol check becomes shared by reads and writes.
- Losing the race re-reads the commits that landed in between. The write retries at the next version, up to `IcebergWrite.MaxAttempts` (4). It fails without retrying in these cases:
  - Another commit changed `protocol` or `metaData`.
  - The write is an `Overwrite` and another commit added or removed files (a concurrent append would otherwise be silently dropped; Delta's WriteSerializable also fails here).
  - The write is an `OverwritePartitions` and another commit added or removed files in a partition this write replaces. Commits to other partitions don't conflict.
  - The table was created concurrently in an `ErrorIfExists` write.
- Modes:
  - `ErrorIfExists` (default): create only.
  - A folder with no `_delta_log/` and no data files: every mode creates version 0. A folder with plain Parquet files and no log fails, as the Iceberg writer does.
  - `Append`: add files.
  - `Overwrite`: remove every live file, then add the new ones.
  - `OverwritePartitions`: remove the live files of the partitions this write touched.
  - Removed files stay in storage for time travel; Uni doesn't vacuum.
- Overwrite keeps the table's schema: a different schema fails, and there is no `overwriteSchema`.
- Uni writes no checkpoints. The protocol makes them optional for writers. Reads stay correct, and Spark or Databricks writers add checkpoints as usual. A long-lived table written only by Uni gets slower to load; writing checkpoints is a follow-up.

Data files:

- Hive-style folders (`country=jp/part-....parquet`). Partition columns are left out of the files.
- `add.partitionValues` uses Delta's string forms (integers in decimal, dates as `yyyy-MM-dd`, null as JSON null).
- Partition types are the ones the Files writer and the Delta reader both allow: string, byte, short, int, long, and date. A table partitioned by any other type (boolean, timestamp, decimal) is refused, and the column is named.
- `add.path` and `remove.path` are relative URIs: the Hive-escaped folder name is percent-encoded once more (`a%3Ab` becomes `a%253Ab`), since readers decode it. Tests use values that contain `:`, `%`, a space, and non-ASCII text.
- `add.stats` holds `numRecords`, plus `minValues`, `maxValues`, and `nullCount` for top-level primitive columns, taken from the Parquet footer stats the core already collects. Skipping engines use them; nested columns get none. Delta stats hold timestamps to the millisecond, so a microsecond min is rounded down and a max is rounded up. Truncating would make engines skip files that hold matching rows.

Protocol (allowlist):

- `withTableProperties` becomes the table's `configuration`. At create, only `delta.appendOnly` and keys outside `delta.*` are accepted. Keys such as `delta.enableDeletionVectors` or `delta.columnMapping.mode` would claim features the protocol lacks, so they are refused.
- New tables are written as `minReaderVersion 1, minWriterVersion 2`. A table with TIMESTAMP_NTZ columns uses `3 / 7` with the `timestampNtz` feature, plus `appendOnly` when `delta.appendOnly` is set.
- Uni writes existing tables only when every writer requirement is one Uni honors:
  - Writer versions 1–2: `delta.appendOnly` refuses `Overwrite` and `OverwritePartitions`; column `delta.invariants` metadata refuses the write.
  - Version 7: only when `writerFeatures` ⊆ {`appendOnly`, `invariants` (with no invariants set), `timestampNtz`, `vacuumProtocolCheck` (only governs vacuum, which Uni doesn't run), `typeWidening` (safe without schema changes)}.
- `deletionVectors` (on by default for new Databricks tables): `Append` only. New files carry no deletion vector, so the append never touches existing ones. `Overwrite` and `OverwritePartitions` are refused, because a `remove` must repeat the deletion vector descriptor of the file it removes. The writer loads such a table's log without the reader's deletion-vector refusal, since it never reads rows. (User's choice on the direction card.)
- Everything else fails with the features named, before any data file is written:
  - writer versions 3–6 (CHECK constraints, generated columns, CDF, column mapping)
  - `columnMapping`, `changeDataFeed`, `checkConstraints`, `generatedColumns`, `identityColumns`, `rowTracking`, `domainMetadata`, `clustering`, `v2Checkpoint`, `inCommitTimestamp`, `icebergCompatV1/V2` (UniForm), and `catalogManaged` / `catalogOwned-preview`
- The reader-side check (`DeltaLog.checkProtocol`) still runs too, since the writer reads the table first.

Schema:

- `Append` and `Overwrite` need the rows' schema to match the table's. Column names are compared case-insensitively, and types and order must match. No schema evolution.
- A nullable column can't be written into a NOT NULL one.
- The Spark type mapping that `UnityColumnTypes` built in #1354 moves to `cloud/delta` (as `DeltaSchema`), so UC `createTable` and Delta `schemaString` share one definition.

Platforms:

- The sync and async writers share the Step machine. Delta writes therefore run on the JVM, Native, Node.js, and in browsers, like Iceberg appends.

Unity Catalog:

- External DELTA without UniForm goes to the Delta writer with a READ_WRITE store. These keep their #1354 behavior:
  - No credentials means no store request.
  - The schema is checked against the UC columns.
  - UC partition columns win.
- These stay refused with `Unsupported`:
  - Managed DELTA: Databricks lets external engines write it only through catalog-managed commits, and OSS UC managed tables are catalog-managed.
  - UniForm: column mapping and Iceberg compat.
  - Tables whose log has `catalogManaged`, through the protocol allowlist, even when UC says EXTERNAL.
- `createTable(..., format = "DELTA")` registers the table as before. Its scaladoc, which says the log must already exist, changes, as do the `writeDataset` scaladoc and design/unity-catalog.md's Writes section. If a server refuses to register an external DELTA table on an empty location, that error is returned unchanged, and the docs say to write the table first and then register it. The first write then creates version 0 from the UC columns and partition columns.
- UC's column metadata isn't updated after a write; it can't drift, because there is no schema evolution.

Docs:

- `design/data-formats.md`: the Delta writer rules (put-if-absent commit, retry and conflict rules, protocol allowlist, no checkpoints).
- `design/unity-catalog.md`: replace "DELTA: Uni has no Delta writer yet".
- `docs/cloud/` Delta and UC pages, `for-ai-agents.md`, and the uni skill and references, with a plugin version bump.

Tests:

- Local and fake-S3 round trips through `ParquetDataset`: create, append, overwrite, partition overwrite, and partitioned tables. They run on JVM, JS, and Native.
- Concurrent writers: one loses the race and retries, and an overwrite conflict fails and cleans up.
- Protocol refusals, with hand-written `_delta_log` fixtures.
- UC external Delta through `FakeUnityCatalog` with vended credentials, plus the refusals.
- On the JVM, the existing writer check scripts gain a step where DuckDB `delta_scan` reads a Uni-written table, if the `delta` extension is available in CI. Otherwise it is a follow-up.

## Alternatives and Why Not?

- **Write the log through delta-kernel / delta-rs:** this adds a JVM-only or native dependency against Uni's minimal-dependency rule, and gives up JS and Native.
- **Atomic rename (HDFS-style) commits:** object stores have no atomic rename. Put-if-absent is what delta-rs and Delta's S3 conditional-write log store use.
- **Retrying an overwrite after a concurrent append:** this silently drops the appended rows. Failing matches Delta's isolation.
- **Writing checkpoints now:** this doubles the scope (a Parquet checkpoint schema plus `_last_checkpoint`). Reads are correct without them.
- **Writing managed Delta through UC's commit coordinator:** catalog-managed commits are still in preview, and the Databricks API for them isn't stable. Revisit later.
