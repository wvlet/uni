# Write Parquet faster from rows

## Goals

- Writing 1,000,000 `lineitem` rows given as maps with Snappy takes at most 800 ms on a DGX Spark (1591 ms with 2026.12.13; 265 ms from columns).
- Every other row shape (sequences, case classes, JSON, nested, sparse) gets no slower, and the files stay the same, byte for byte.

## Background

- A row is packed as MessagePack, then read back column by column into a staging area, and copied to the column writers once the whole row fits.
- A JFR profile of map rows: packing 29%, finding columns by name and reading the packed values back 32%, column writers 28%, encoding and compression 8%.
- A Scala map of more than 4 keys iterates in hash order, so matching keys by position fails on the first key. Every key of every row is then decoded to a String and searched for.

## Design

- Lane: Standard, direction approved in the goal. No public API change.
- Map and sequence records stage their values directly. Only values without a fast path (nested values, decimals as text, and so on) go through MessagePack, one value at a time, so conversions keep one definition.
- Each struct remembers the key order of the last map, so rows that repeat it, in any order, need no lookup. This covers JSON, packed maps, and nested structs.
- The matching rules stay: exact names before loose ones, the first of repeated keys counts, and a rejected row leaves nothing behind.

## Alternatives and why not

- Remember the key order only: keeps the packing cost, which alone is more than the target allows.
- Sort map keys into schema order before packing: the same, and nested maps gain nothing.
