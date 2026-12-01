# Write Parquet page CRCs, and verify them on read as an option

## Goals

- Files Uni writes carry page checksums, so any reader can detect corruption in storage or transit.
- A reader that wants the check can turn it on, and a damaged page fails with the column's name instead of giving wrong values.

## Background

- Uni parses `PageHeader.crc` but ignores it, and always writes none. Both corrupt-checksum files of apache/parquet-testing read without an error; pyarrow's default does the same.
- The format defines one rule for every page type: CRC32 (the gzip polynomial) of the page bytes as stored, after compression and without the header. For v2 pages that includes the uncompressed levels.
- `wvlet.uni.io.CRC32` (byte-at-a-time table) exists for zip, Avro, and Iceberg deletion vectors. The JVM and Native have a faster `java.util.zip.CRC32`.
- Other sessions work on writer statistics and the pyarrow/DuckDB read-back CI job, and on `Variant.scala`. This change stays out of both.

## Design

Lane: Standard (adds a public option and may change what every written file contains). The direction was approved when the session was launched; merging was not.

- User flow: a caller who distrusts storage adds `ParquetReadOptions.default.withVerifyChecksums(true)`. A bad page throws a `ParquetException` naming the column. Without the option nothing changes, so dropping it is the way to read what is left of a damaged file.
- Off by default on read. Pages without a CRC are accepted, and pages that are skipped are not checked.
- The check happens where a page's stored bytes are first used, before decompression. Both cursors (eager and selective) need it; dictionary-codes-only and async reads go through them.
- A dictionary page kept for later is checked when it is decoded, so an unused dictionary costs nothing.
- Dataset reads carry the same read options, so they verify too. Delta checkpoints, Iceberg delete files, and compaction inputs are read without caller options and stay unverified, and the npm package does not expose the option yet.
- Write: measure first on JVM, Node.js, and Native. On by default if the cost is under about 2% of write time, otherwise an option that is off. If platforms differ, the choice goes to the user.
- `wvlet.uni.io.CRC32` keeps its API and gets a faster implementation, rather than adding a second CRC32.
- The corrupt and matching files of apache/parquet-testing are vendored.
- Tests cover the corrupt and matching files, every page type and decode path, and files Uni writes. pyarrow with `page_checksum_verification=True` is checked by hand.
- Read-back CI: the job that #1255 added reads with CRC verification, and checks that damage to each column chunk is detected.

## Alternatives and Why Not?

- **Verify by default.** Costs decode time on every read, and other readers don't.
- **Check all pages of a chunk up front.** Pays for pages a filter skips.
- **Verify in `ChunkInput`.** It serves raw byte ranges and has no page headers.
