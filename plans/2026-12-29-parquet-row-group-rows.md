# End a Parquet row group at a number of rows

## Goals

- A writer can limit the rows of a row group, so that engines that split files by row group get enough parts from files with narrow columns.

## Background

- `rowGroupSize` limits only encoded bytes (16 MiB by default), and narrow columns fit millions of rows in that.
- wvlet turns a row limit into bytes from a sample of the first rows. That costs an extra encode, and is wrong when the first rows aren't typical.

## Design

Lane: Standard, approved by the user on 2026-12-29 — a new option of the public API.

- `ParquetWriteOptions.withRowGroupRows(n)` ends a row group at `n` rows or at `rowGroupSize` bytes, whichever comes first. `noRowGroupRows()` removes the limit.
- The limit is exact for rows and for column batches, also when a batch crosses it.
- It is off by default, and default output stays byte-identical.
- A file of more than 32,768 row groups has no row group ordinals, since the field has 16 bits. A row limit makes such files more likely.
- Temporary files of a sorted Iceberg compaction ignore the limit.

## Alternatives and Why Not?

- **Let callers flush a row group.** Every caller would count rows itself and split its batches at the limit.
