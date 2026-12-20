# Overwrite Delta tables that have deletion vectors

## Goals

- Let `Overwrite` and `OverwritePartitions` write to Delta tables whose protocol lists `deletionVectors`. Today `DeltaWrite.checkWritable` refuses them ("has deletion vectors enabled").
- Databricks turns deletion vectors on by default, so most Unity Catalog external Delta tables refuse overwrites today, while appends to them already work.
- Uni stays a copy-on-write writer: it never writes deletion vectors, it only removes files that have them.

## Background

- In the Delta protocol, a table with deletion vectors identifies a live file by the pair (`path`, deletion vector `uniqueId`), not by `path` alone. `uniqueId` is `storageType` + `pathOrInlineDv`, plus `@offset` when an offset is set.
- DELETE, UPDATE, and MERGE with deletion vectors keep the data file. They commit `remove(path, old DV)` and `add(path, new DV)` for the same path. The order of those two lines in a commit isn't fixed.
- A `remove` must carry the `deletionVector` descriptor of the `add` it removes. A `remove(path)` with no descriptor names a different logical file:
  - Readers that follow the spec keep `(path, DV)` live, so the old rows come back next to the new ones.
  - Time travel and VACUUM lose track of the DV file. Spark's VACUUM keeps the DV files that tombstones reference within the retention period, so a tombstone without the descriptor lets VACUUM delete a DV file that time travel to the previous version still needs.
- The descriptor fields are `storageType` (`u` relative on-disk, `p` absolute path, `i` inline), `pathOrInlineDv`, `offset` (absent for inline), `sizeInBytes`, `cardinality`, and an optional `maxRowIndex`.
- What `DeltaLog.replay(forWrite = true)` does today:
  - It keeps files that have deletion vectors, but `AddFile` stores only path, partition values, and size, so the descriptor is lost.
  - It keys live files by `path` alone. A DML commit that lists `add(p, dv2)` before `remove(p, dv1)` drops the live file `p`.
  - It applies checkpoint `remove` rows (tombstones) to the checkpoint's `add` rows. Checkpoint row order is arbitrary, so a tombstone `(p, dv1)` can drop the live `(p, dv2)`.
  - Appends never use the file list, so this is harmless today. An overwrite built on it would miss files and leave their rows in the table.
- Conflict checks today: when `Overwrite` loses the race for a version, it fails on any `add` or `remove` committed in between. `OverwritePartitions` fails on one whose `partitionValues` fall in a replaced partition. A DML commit with deletion vectors always has an `add` with partition values, so these rules already catch DELETE, UPDATE, and MERGE in a replaced partition.

## Design

Lane: Standard. The user set the lane, and the change alters which writes Uni accepts on existing tables.

User flow:

- A user overwrites a Databricks external Delta table through `UnityCatalog.writeDataset`, or a local or object-store table through `Parquet.writeDataset`, using `withMode(Overwrite)` or `OverwritePartitions`.
- Today the write fails before any file is written. After this change it commits one version that removes the replaced files, with their deletion vectors, and adds the new files. Spark, delta-rs, and DuckDB read the new version.
- If a concurrent DELETE, UPDATE, or MERGE touches the replaced files, the write fails as other overwrite conflicts do: it deletes its own data files, and the message names the conflicting version. The user retries.

Decisions:

- **Replay keys files by (path, DV uniqueId)** in both reader and writer modes, and `AddFile` keeps the `deletionVector` descriptor as the log has it. Null checkpoint columns are dropped from the descriptor.
- **Checkpoint tombstones don't cancel checkpoint adds**: a checkpoint's `add` rows are the live set, and its `remove` rows only matter for VACUUM. The reader shares this fix. For tables without deletion vectors it changes nothing, unless a checkpoint lists the same path as both live and removed.
- **`remove` repeats the descriptor**: each `remove` gets the `add`'s `deletionVector` object unchanged, beside the fields it has today (`path`, `deletionTimestamp`, `dataChange`, `extendedFileMetadata`, `partitionValues`, `size`). Replay reads only `storageType`, `pathOrInlineDv`, and `offset`, to build the key. The `remove` copies the whole descriptor unchanged, so inline and on-disk descriptors take the same path.
- **No row-tracking fields**: `baseRowId` and `defaultRowCommitVersion` stay out, because `rowTracking` isn't in the writer allowlist, so such tables are still refused.
- **Conflict rule addition**: for `OverwritePartitions`, a concurrent `add` or `remove` also conflicts when its path is one this write removes. The protocol makes `remove.partitionValues` optional, so a DML commit without them would otherwise pass as a null partition. `Overwrite` already fails on any concurrent file change. After a retry, the removals still match the live descriptors, because any change to those files fails the write.
- **The refusal goes**: `checkWritable` stops refusing overwrites of `deletionVectors` tables. The `delta.appendOnly` refusal, the managed Delta and UniForm refusals, and the put-if-absent rule stay as they are.
- **Reads don't change**: the Delta reader still refuses tables with deletion vectors, by name. Uni can overwrite such a table but can't read it back, and the docs say so.
- **Tests** (JVM, JS, and Native, no network): fake tables whose files carry inline and on-disk descriptors, plus a DML commit with `add` listed before `remove`. The tests check:
  - The overwrite's `remove` actions carry the exact descriptors.
  - `OverwritePartitions` leaves the other partitions' files, and their descriptors, untouched.
  - A concurrent DV-changing commit fails both modes.
  - A concurrent commit with a single `remove(path)` without `partitionValues` (a DELETE that dropped every row of a file being replaced) fails `OverwritePartitions`.
  - The reader no longer drops a live file because of a same-path tombstone.
- **Validation outside CI**, results in the PR:
  - Local Spark with delta-spark (`uv run --with pyspark --with delta-spark`, Java is installed) creates a real table with deletion vectors and runs a DELETE on it.
  - Uni then runs `Overwrite` and `OverwritePartitions` on that table.
  - delta-rs (`uv run --with deltalake`) and DuckDB (`duckdb-cli==2.0.1`, delta extension) read the result and must return exactly the expected rows.
  - Spark reads the result too, and time travel to the previous version still returns that version's rows.
  - VACUUM check: set the DV files' mtime back 2 hours and run `VACUUM t RETAIN 1 HOURS DRY RUN` with the retention check off. The DV files must not appear. As a control, a copy whose `remove` lacks the descriptor must list them.
  - If Spark can't run here, hand-written inline and on-disk descriptors (Uni has the roaring-bitmap encoding from Iceberg DVs) are the fallback.
- **Docs** (public behavior changes):
  - Update the refusal rule in `design/data-formats.md` (Delta writes, "Append only" on `deletionVectors`).
  - Update `docs/cloud/delta.md`, `docs/cloud/unity-catalog.md`, `docs/cloud/index.md`, and `docs/guide/for-ai-agents.md` (the "deletion-vector tables take appends only" line).
  - Update the uni plugin skill's `references/parquet.md` (the same line) and bump `plugins/uni` `plugin.json`.

## Alternatives and Why Not?

- **Read and rewrite rows of files with DVs**: Uni's reader doesn't apply Delta DVs yet, and an overwrite drops those rows anyway, so it doesn't need them.
- **Keep refusing, but also refuse appends**: this protects nothing. Appends never touch existing files.
- **Disable deletion vectors on the table first (`ALTER TABLE ... SET TBLPROPERTIES`)**: Uni doesn't change table properties, and existing DVs would still need the descriptor in `remove`.
