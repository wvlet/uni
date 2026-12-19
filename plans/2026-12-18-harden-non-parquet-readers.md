# Harden the non-Parquet readers against hostile input

PR 3 of 3 from the shared design note `plans/2026-12-18-untrusted-input-hardening.md` (from the
codec session; the approved direction). PR 1 covers codecs and their call sites, PR 2 the Parquet
reader. This PR covers the other readers.

Lane: Standard, direction approved in the launch request. Merge authorization quoted there:
"enhance test cases/property tests/lean and fill the security hole as much as possible. creating
new sessions and auto-merge is allowed with auto-pr process".

## Scope

- Avro: block counts bounded by the remaining bytes, or by a per-file budget for zero-width items.
  Schema and value depth limit of 128. A bare type-name schema parses, and bad schema JSON fails
  with ParquetException.
- msgpack: a nesting limit of 512 in `unpackValue` and both JSON writers, `sizeHint` capped by the
  remaining bytes, Long skip counts, and `ReadCursor.skipBytes` bounds.
- XML: an element depth limit of 512.
- MPC1: block sizes checked one by one without overflow. msgpack errors in names and columns
  become MPC1Exception.
- Deletion vectors: strictly increasing positions, runs that stay inside their container, a cap at
  the delete file's `record_count`, and an overflow-safe blob range.
- Delta/Iceberg: reject `.` and `..` path segments after decoding.
- REST catalog `s3.endpoint` with ambient credentials: the leak is confirmed. The user chose to
  ship the fix in this PR: without vended keys, only the user's own `s3.endpoint` applies.

## Tests

Each hole has a regression test. Property tests cover Avro and msgpack round trips, random tails
and prefixes, deletion-vector round trips, and random XML. `ReaderFuzzTest` fuzzes Avro, deletion
vectors, and MPC1.
