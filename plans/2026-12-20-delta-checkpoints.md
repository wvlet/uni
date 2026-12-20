# Delta checkpoints

## Goals

- Uni's Delta writer writes a checkpoint every `delta.checkpointInterval` commits (default 10). Then a table that only Uni writes loads in bounded time: the latest checkpoint plus at most 9 commits, not every commit since version 0.
- Every checkpoint is one that delta-rs and DuckDB (delta-kernel-rs) read correctly, as checked in CI scripts. Spark and Databricks compatibility rests on writing Spark's checkpoint schema and types. It must never change the table's state, and it must never conflict with a commit from another writer.

## Background

- PR #1356 writes only `_delta_log/N.json` and lists "no checkpoints" as a known limitation.
- The protocol makes checkpoints optional for writers. Readers must work when `_last_checkpoint` is missing or stale: it is only a hint, and readers list the log from there.
- `DeltaWrite.load` already starts from a checkpoint. It calls `DeltaLog.plan`, which picks the newest complete checkpoint (single-file or multi-part) and fetches only the commits after it. The Uni reader ignores `_last_checkpoint` and lists `_delta_log/` itself. Once Uni writes checkpoints, its own writes and reads speed up with no change to the read path.
- `DeltaLog.replay` keeps only an `add`'s path, partition values, and size. It reads only the `protocol`, `metaData`, `add`, and `remove` columns of a checkpoint, and ignores `txn` everywhere. A checkpoint needs whole actions:
  - every field of a live `add`: `stats`, `tags`, `modificationTime`, and `deletionVector`. Dropping `deletionVector` on a deletion-vector table would bring deleted rows back.
  - `remove` tombstones that have not expired
  - the latest `txn` of each application ID. Spark streaming uses it for exactly-once writes, and losing it would duplicate data.
  - `protocol` and `metaData`
- The writer accepts only tables whose features it understands (`DeltaWrite.checkWritable`). `v2Checkpoint`, `rowTracking`, and `domainMetadata` are refused, so a classic checkpoint has no feature-specific columns to carry. Deletion vectors are the exception: their `add` must be copied with its `deletionVector`.
- `Parquet.newRecordWriter(out, schema)` writes JSON records with an explicit nested schema to bytes on every platform, so a checkpoint needs no new dependency.

## Design

Lane: Standard. This adds a new kind of file that Uni writes into other engines' tables, and a table property.

User flow:

- A user appends to or overwrites a Delta table, as today. No new API.
- When the commit lands at a version that is a multiple of the interval, the same write also creates `_delta_log/{v:020d}.checkpoint.parquet` and updates `_delta_log/_last_checkpoint`.
- The user sees nothing new. Later loads by Uni, Spark, delta-rs, and DuckDB start from the checkpoint.
- If the checkpoint fails (a network error, or a store refusal), the write still succeeds. The commit has already landed, and a checkpoint is optional. Uni logs a warning with the table path and the error message, never a credential. The next interval tries again.

Decisions:

- **When:** after a commit at version `v > 0` where `v % interval == 0`. The interval is the table's `delta.checkpointInterval`, or 10. An interval that doesn't parse, or one below 1, means 10.
- **Format:** classic single-file V1 checkpoints. They need no reader or writer feature, so every reader can read them. Uni does not write V2 checkpoints, multi-part checkpoints, or `stats_parsed` and `partitionValues_parsed` columns.
- **Schema:** the standard checkpoint columns `txn`, `add`, `remove`, `metaData`, and `protocol`, with Spark's types. Each row holds one action. `add.stats` stays a JSON string, as Spark writes it with the default `delta.checkpoint.writeStatsAsJson`.
- **Content:** the table's state exactly at `v`:
  - When no other commit landed between the loaded base and `v`, the state is the loaded base plus this write's actions.
  - After a retry, Uni reads the log again with the version fixed at `v`, so later commits from other writers never enter the checkpoint.
  - `DeltaLog.replay` keeps the whole JSON of each live `add`, tombstone, and `txn` for this, and also reads the `txn` column of an existing checkpoint, so a later Uni checkpoint keeps it.
  - `add` and `remove` rows are written with `dataChange = false`, as Spark's checkpoints are.
- **Tombstones:** a `remove` stays while its `deletionTimestamp` is within `delta.deletedFileRetentionDuration` (default `interval 1 week`). If the value doesn't parse, or a `remove` has no `deletionTimestamp`, the tombstone stays. Keeping too many tombstones is always safe; dropping one early is not.
- **No conflict with other writers:** the checkpoint is created with put-if-absent (`Step.Create`: a conditional PUT on object stores, and a temp file then a hard link on local disks), like a commit. If the file already exists, another writer checkpointed `v`, and Uni skips the step. Uni never writes or deletes a commit file for a checkpoint.
- **`_last_checkpoint`:** written after the checkpoint as `{"version", "size", "sizeInBytes", "numOfAddFiles"}`, with a plain overwrite (`Step.Put`). When the log listing shows the file, Uni reads it first and skips the write if it names a newer version. A file that doesn't parse counts as absent. Concurrent writers can still leave the hint stale, and the protocol allows this. Readers, Uni included, list forward from it.
- **Failure isolation:** the checkpoint is a separate step that runs after the commit is confirmed, in both the sync and the async writer, and each recovers its error. Inside `run()`, an error after the create would start `verify`. If `verify` then failed too, a committed write would be reported as failed.
- **Table property:** Uni reads `delta.checkpointInterval` from the table, for example one that Spark created. New tables made by Uni still accept only `delta.appendOnly`, so they use the default of 10 (a question on the card).
- **Platforms:** the checkpoint is part of the shared `Step` chain, so sync and async writers on the JVM, JS, and Native all write it.
- **Tests** (all platforms, fakes, no network):
  - a round trip across the interval that reads from the checkpoint alone, after deleting the earlier commits
  - a checkpoint built on the existing Spark-written fixture checkpoint keeps `deletionVector`, `tags`, and `stats` field by field, and writes Spark's physical types (INT32 for `minReaderVersion`, `offset`, and `sizeInBytes`)
  - deletion vectors, tombstones, and `txn` survive a checkpoint
  - an existing checkpoint is skipped
  - a stale or missing `_last_checkpoint` still loads
  - a concurrent commit at `v+1` stays out of the checkpoint at `v`
  - a failed checkpoint still returns a committed write
- **Validation:** `uni/scripts/check-writer-with-duckdb.sh` gains a Delta table with 12 commits. DuckDB 2.0.1 `delta_scan` and delta-rs (`uv run --with deltalake`) read it with the commits before the checkpoint deleted, so only the checkpoint can serve them.
- **Docs:**
  - `design/data-formats.md` "Delta writes": replace "No checkpoints" with these rules.
  - The docs/cloud Delta page and `for-ai-agents.md`: Uni writes checkpoints every `delta.checkpointInterval` commits.
  - The uni skill, with a `plugin.json` version bump.

Out of scope: log cleanup (`delta.logRetentionDuration`), VACUUM, deletion-vector overwrites, and live server checks. The S3 listing still covers every commit, since there is no log cleanup. Listing from `_last_checkpoint` with start-after becomes useful only once old commits are cleaned up.

## Alternatives and Why Not?

- **V2 checkpoints:** they need the `v2Checkpoint` reader and writer features. Turning them on would lock older readers out of the table, and Uni's own reader refuses them today.
- **Building every checkpoint by reading the log again:** this is simpler, but it fetches up to 10 more files on most writes. Reusing the loaded state is exact when no other commit landed, so Uni reads the log again only after a retry.
- **Failing the write when the checkpoint fails:** the data has already committed. Failing would tell the caller their write was lost when it wasn't, and a retry would duplicate rows.
- **Overwriting an existing checkpoint (`Step.Put`):** checkpoints for a version should be identical, but a put-if-absent create avoids racing another writer's upload and costs nothing.
- **Checkpointing in the background:** there is no background executor on JS or Native, and it would hide the result from tests. The extra cost falls on one write in ten.
