# Parquet: skip the pages of list columns without a selected row

## Goals

- Reading a few rows of a list column (embeddings, about 3 KB a row) decodes only the pages that hold them, by filter or by row position, on every platform.
- It works for files that already exist, with no change to what Uni writes.

## Background

- `SelectiveCursor` skips pages of flat columns only: there, a page header's value count is its row count. A list column is decoded whole.
- Uni writes data pages v1 and no offset index, so an offset index can't be the way to find a page's rows. DuckDB writes the same way.
- A page's repetition levels say how many rows start in it, and whether it begins inside a row. They come first in the page, and take a few bytes per long list.

## Design

- Lane: Express (pre-approved work item, internal reader change, same results).
- The cursor counts a page's rows from its repetition levels. For uncompressed and Snappy pages, and all v2 pages, it reads only that prefix; other codecs decompress the page, but still skip its values.
- A row may continue into the next page. Such a page is skipped only when the continued row isn't selected either.
- Chunks whose decoded size might pass the batch limit are decoded whole, as now.
- From local files, a filtered read takes list chunks page by page instead of fetching them whole.
- Tests compare with a full read: random nested files, small pages, v1 and v2, and the Apache and DuckDB files.

## Alternatives and Why Not?

- Offset index: absent from the files that matter. It could later save reading page headers in files that have one.
- Writing an offset index or v2 pages: changes stored files, and doesn't help the existing ones.
