# Correct Parquet writer min/max, checked by pyarrow and DuckDB in CI

## Goals

- Files Uni writes never carry min/max bounds that exclude their own values. Today a FLOAT16 column can make DuckDB drop matching rows.
- CI reads Uni's Parquet files with two independent engines, so writer bugs that Uni's own reader cannot see fail a pull request.

## Background

- Every byte-backed column except DECIMAL is compared as unsigned bytes. FLOAT16 and FIXED(12) TIMESTAMP are little-endian, and INTERVAL, GEOMETRY, and GEOGRAPHY have no defined order. The last three were reproduced with values under 64 bytes before the fix.
- The footer declares `TYPE_DEFINED_ORDER` for every column, so other readers trust these bounds.
- Uni refuses to filter FLOAT16, so round trips through Uni pass with wrong bounds.
- `check-writer-with-duckdb.sh` covers values well, but no workflow runs it.

## Design

Lane: Express — a correctness fix with a diagnosis supplied and approved in the request, plus tests. The request says not to merge, so merging is on hold.

- FLOAT16 bounds compare numerically, skip NaN, and write zero as -0.0 / +0.0, as FLOAT and DOUBLE do.
- Bounds are written only for a physical and logical type pair whose order the spec defines. Every other pair keeps its null count and gets no min/max, including annotations that don't belong on the physical type, so an unknown future type is safe by default.
- DECIMAL, STRING, ENUM, JSON, BSON, UUID, plain binary (the VARIANT children included), and every valid numeric type keep their bounds.
- Tests assert on footer statistics, and both CI checks are shown to fail with the old `ColumnStats`.
- The sample writer gains a file for each codec and dictionary setting, with small and large adversarial values, and several row groups. Each has a JSON file of the values handed to the writer, so the check does not depend on Uni's reader.
- The DuckDB script keeps its SQL checks and gains the FLOAT16 query and the new files. A pyarrow script beside it checks values and recomputes every row group's bounds.
- CI pins both versions and installs them with uv, which the JVM job already sets up: the `duckdb-cli` and `pyarrow` packages. A pull request that touches only the scripts also runs them.
- The script path in the scaladoc and in the writer ADR is corrected, and the ADRs that the change makes inaccurate are updated.

## Alternatives and Why Not?

- **List the types to exclude.** A type added to the format later would get wrong bounds until someone notices.
- **Make `x = 5.0` a Uni test only.** Uni does not filter FLOAT16, so the bug stays invisible there.
- **Change dataset sort order too.** It has a related gap, but changing which sort keys are accepted is a separate behaviour change.
