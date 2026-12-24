# Parquet reads whose filter keeps every row

## Goals

- A dataset read with a filter that matches every row is as fast as before PR 1468 (at most 3% slower).
- Selective filters keep their gains.

## Background

- Since PR 1468, a dataset decodes the filter's columns first, and the other columns only for the rows that remain.
- That second step uses a reader made for picking rows. When every row remains it has nothing to skip, and it is slower than the bulk reader of unfiltered reads. The read got about 10% slower.
- By default, one batch holds a whole row group.

## Design

- Lane: Express. An internal performance change with no change in results or API.
- When one batch holds a whole row group and all its rows are still selected, decode the remaining columns with the bulk reader.
- Do the same when at least 35% of the rows are selected and they are spread evenly, then drop the other rows. Measurements showed the current reader up to 1.3x slower than before PR 1468 there too.
- Keep the current reader when the selected rows leave gaps that can hold whole pages, since it skips those.
- Decide per filter step, from the rows the steps before it kept.
- Columns that might not fit in one batch, or in `maxDecodedBytes`, keep the current reader.

## Alternatives and Why Not?

- Prove from row-group statistics that every row matches: it helps only data that is sorted or tightly bounded, and wrong statistics would return wrong rows.
- Switch readers between the batches of a row group: the bulk reader can't skip pages, so sorted data would lose the gains of filtering first.
