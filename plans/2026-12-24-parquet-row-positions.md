# Read Parquet rows by position

## Goals

- A caller that already knows which rows it wants, such as an index, reads only those rows. Wvlet's full-text search fetches 10 rows from row groups of 5.8M, and spends most of its time there.

## Background

- `SelectiveCursor` already decodes chosen rows only, but only a row filter can choose them. Wvlet works around that by decoding a key column and filtering by its values.
- Even a selective read fetches whole column chunks. For a few rows of a large row group, copying those bytes costs more than decoding.
- Uni writes no page index, so a reader must walk the page headers to find a row.

## Design

Lane: pre-approved (goal "Wvlet full-text search", decision D4).

- `ParquetReadOptions.withRowPositions(positions)`: positions in the file, from 0. A row group's rows are named the same way.
- Rows come in file order, each once, so unsorted or repeated positions are harmless. No positions give no rows. A position outside the file fails when the read starts, since it usually belongs to another file.
- With a filter, a row must satisfy both. Rows a table deleted stay hidden.
- A dataset refuses positions, as they name rows of one file.
- Positions pick rows before any column is decoded. List and map columns are still decoded whole.
- From local files and memory, chunks are read page by page when few rows are wanted. Over HTTP and object stores, where each read is a request, chunks are fetched whole as before.
- Reads without positions take the same path as before.

## Alternatives and Why Not?

- **Positions within a row group.** Shorter for one caller, but `readBatches` and `readRows` need positions in the file.
- **Results in the order asked for.** Needs a second gather, and the caller can do it.
- **Read the page index.** Helps remote files whose writer made one. Uni's files have none; left for later.
