# Iceberg: commit only on the snapshot that the caller read

## Goals

- A write computed from an Iceberg table's rows can require that the table still has the snapshot those rows came from. Otherwise it fails, and doesn't drop what another writer committed.

## Background

- An overwrite of the whole table that loses the commit race is moved onto the new snapshot and still removes every file. That is right for "replace whatever is there", and wrong for rows made from the old snapshot: a concurrent append is lost.
- `withReplacedFiles` avoids this, but only when the rows keep the table's columns. An engine such as Wvlet also runs `from t select id save to t`.
- A caller can check the table just before the commit, but can't close the gap between that check and the commit.

## Design

- Lane: Express (pre-approved work item, opt-in, no change without the option).
- `ds.snapshotId` gives the snapshot a dataset read, and `withExpectedSnapshot(ds.snapshotId)` makes the write require it.
- The write checks when it opens, before any file is written, and again after each lost race (a lost put-if-absent, or a 409 from a catalog).
- The expected snapshot is an `Option`: `None` means the table had no snapshot yet, so an append to an empty table conflicts too.
- A commit that changes no snapshot, such as a new table property, doesn't conflict: the write is retried as now.
- The failure is a public `IcebergSnapshotConflict`, so callers don't match on messages. The commit has not landed, and the write's files are deleted as after other failures.
- It works with every write mode, for tables at a path and in a REST catalog. On anything but an Iceberg table, it is refused.

## Alternatives and Why Not?

- Always fail an overwrite that lost a race: breaks callers that mean "replace whatever is there".
- Assert the metadata file instead of the snapshot: property changes and compaction-free maintenance would conflict without need.
