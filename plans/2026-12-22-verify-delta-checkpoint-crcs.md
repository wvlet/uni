# Always verify the page CRCs of Delta checkpoints

## Goals

- A damaged Delta checkpoint fails the read or write that loads it, instead of changing which files are live.

## Background

- `withVerifyChecksums(true)` reaches data files only. The Delta log is read when the table opens, before read options are known.
- Since #1378, Iceberg position and equality delete files are always verified, and the row-lineage columns follow the caller's option. Delta checkpoints are the last table-owned Parquet files read without a check.
- A writer copies checkpoint actions into the next checkpoint with valid CRCs, which would hide the damage for good.

## Design

Lane: Express. Direction pre-approved by the goal run; a small fix with no new option.

- Checkpoint pages are always verified, for reads and writes, the same rule as for delete files and deletion vectors. No setting has to reach the open.
- The error names the checkpoint file, since the caller never asked for this check.
- Pages without a CRC are still accepted, so checkpoints of writers that store none read as before.
- Tests damage the columns a read uses, and the `txn` column that only a writer loads.

## Alternatives and Why Not?

- **A `ParquetDatasetOptions` setting.** The damage is silent, so a caller would not know to turn it on.
- **Read the log again once read options are known.** Opens the log twice, and the schema already came from unchecked pages.
