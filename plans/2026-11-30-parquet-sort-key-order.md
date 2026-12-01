# Reject dataset sort keys that have no defined order

## Goals

- A file that records `sorting_columns` is sorted in the order other engines use for that column.
- `withSortBy` and the min/max statistics share one definition of a column's order, so a later change to one can't miss the other.

## Background

- The sort ADR (2026-11-21) says sort order is the statistics order. #1255 narrowed statistics to the (physical, logical) pairs whose order the Parquet spec defines; the sort still decides on its own.
- Reproduced on main with the batch writer, sorting 256, 1, -1, 2 (little-endian in the byte columns). Every file below records `sorting_columns` and has no min/max:
  - FIXED(12) TIMESTAMP, BYTE_ARRAY TIMESTAMP, and BYTE_ARRAY DATE come out as 256, 1, 2, -1. For FIXED(12) TIMESTAMP, which is a little-endian integer, this is wrong. For the other two there is no right order to compare with.
  - FIXED(12) UUID and INT32 INTEGER(64, unsigned) come out in unsigned order, and INT32 TIMESTAMP, INT64 DATE, INT64 TIME(MILLIS), and INT64 UNKNOWN in signed order. The spec doesn't define an order for any of them.
- A sweep of every physical and logical type shows the sort accepts all annotations except FLOAT16, INTERVAL, GEOMETRY, GEOGRAPHY, unknown ids, and unsigned integers on a non-integer column. So STRING on FIXED or DATE on BOOLEAN, for example, is a valid key today.
- The check is in the one dataset writer that all shapes (typed, record, batch, sync, async) use. It runs when the writer is created, before any file changes.
- The record writer refuses many of these types, but takes BOOLEAN with any annotation, INT32 with any INTEGER width, and INT64 with any signed INTEGER width. So record callers are affected too, not only batch callers.
- INT96: a schema made with the builder can't hold it. From reading the code, one read from a file can, and there the sort check is what refuses the key first. It must stay refused.

## Design

Lane: Standard — it rejects sort keys that are accepted today.

- User flow:
  - Who: someone writing batches or records with a schema from another tool's file, sorted by such a column.
  - `withSortBy("ts")` on a FIXED(12) TIMESTAMP column now fails when the writer is created, before any file is written or an overwrite deletes anything. It is the existing IllegalArgumentException, "has no defined sort order", naming the column and type. The async writers report it when they are created too.
  - An Iceberg write checks its own types first, so a type Iceberg can't hold still fails with Iceberg's ParquetException.
  - Recover: drop that sort key, sort by another column, or convert it to a type with an order, such as an INT64 TIMESTAMP.
- One definition, an order per column chosen once from its physical and logical type, is used by both. Statistics keep no min/max and the sort refuses the key when the column has no order. Statistics bytes don't change.
- FLOAT16 has an order for statistics, but the sort still refuses it. It is the only type the two treat differently, and is written down as such.
- Float comparisons stay separate, as the ADR says: the sort puts NaN last and -0.0 before 0.0, while statistics skip NaN and treat the zeros as equal.
- INT64 with INTEGER(8, 16, or 32) and INT32 with INTEGER(64) are rejected, though signed ones sort numerically today: the spec doesn't pair them, and statistics already write no bounds for them.
- UNKNOWN columns are rejected too: the type is for columns of nulls, so a sort by one does nothing.
- Valid keys keep working and keep their order: booleans, integers (signed and unsigned, 8 to 32 bits on INT32 and 64 on INT64), floats, dates, times, timestamps, DECIMAL in every physical type, strings, ENUM, JSON, BSON, plain binary and fixed, and UUID(16).
- Files already written with a wrong sort are not repaired; rewrite them without that key.
- Tests write a sorted file for each valid type with values whose byte and numeric orders disagree, reject every other physical and logical pair, and reject INT96 from a file schema. The ADR and `docs/cloud/parquet.md` list the accepted types.
- No DuckDB or pyarrow sample: the bug is now an error, so there is no file to read back, and the order of valid keys doesn't change.

## Alternatives and Why Not?

- **Sort FIXED(12) TIMESTAMP numerically.** A feature, and statistics have no order for it either since #1255.
- **Sort by such keys, but don't record `sorting_columns`.** Removes the false claim but keeps a sort whose order means nothing, with no sign to the caller.
- **Only log a warning.** The wrong metadata still reaches other engines.
