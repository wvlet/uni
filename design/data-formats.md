# Data formats

This page owns the rules shared by Uni's readers and writers (Parquet, Iceberg, Delta, MPC1, Weaver codecs) and how their test fixtures are made. User-facing behavior is in [`docs/cloud/`](../docs/cloud/) and [`docs/core/weaver.md`](../docs/core/weaver.md).

## Readers and writers

- A typed reader of a schema-on-read format (MPC1) returns null for a value of another type, as it does for nil; only corrupt bytes throw. One stray value must not abort a whole query.
- `ColumnOrder` is the one definition of value order, for statistics and sort keys alike.
- `LocalDate` and `LocalTime` have shared Weavers on every platform. Other `java.time` types exist only in the JVM-only `JvmWeaver` and otherwise fall back to `{}`. A new shared one follows the `LocalDate` pattern and checks what Scala.js's `java.time` provides ([Platforms](platforms.md#scalajs)).
- The Parquet reader treats every count in the footer and page headers as hostile:
  - Before a value count sizes a buffer, it checks the count against the bytes that can hold it, for example 8 bytes per PLAIN INT64 or 4 per BYTE_ARRAY length.
  - Encodings that legally expand (RLE levels, dictionary indices, DELTA, codec output) count against `ParquetReadOptions.maxDecodedBytes`, which defaults to 2 GiB per column. The reader checks a page's level, value, scratch, and decompressed bytes against it before it allocates them.
  - Chunk ranges are checked as `length > size - offset`, never `offset + length > size`.
  - Thrift lists and maps count toward the struct depth limit.
  - A new decoder or encoding path adds its scratch bytes to `ValueDecoder.scratchBytesPerValue`, and a crafted test to `MalformedPageTest` ([`HostileInput`](../uni/src/test/scala/wvlet/uni/cloud/parquet/HostileInput.scala) builds such pages).
- Iceberg and Delta reads and Iceberg appends run in browsers through the `...Async` methods; the other `Iceberg.*` operations and `IcebergRestCatalog` are synchronous and run on the JVM, Native, and Node.js. Searching `uni/.js` for "iceberg" finds nothing, because browser support comes through shared async code.

## Untrusted input

- Every decoder checks a declared output size against its input before allocating (`DecodeBounds.checkExpansion`: Snappy 32x, LZ4 256x, DEFLATE 1032x, zstd 32768x). Brotli has no useful bound, so it, zstd, and gzip start sizes past `DecodeBounds.EagerAllocation` (1 MiB) small and grow as bytes decode. A forged header then costs only what the input really decodes to.
- gzip and DEFLATE take a `maxSize` (`Gzip.decompress(data, maxSize)` on every platform). Pass the size you expect, or `Inflate.maxSizeOf(length)`, never no limit. Decoding into a fixed buffer must also not allocate per gzip member or LZ4 frame: thousands of empty members are a few KB.
- Decoder entry points check their input range with `DecodeBounds.checkRange` (`length > size - offset`, never `offset + length > size`), because Native's reads are unchecked. `spec/lean/UniSpec/DecodeBounds.lean` proves the form.
- `CodecAllocationTest` (JVM) bounds each decoder's allocation by `ratio x input + 32 MiB` for corrupt bytes and sizes up to 2 GiB. A new decoder joins it and `CodecFuzzTest`'s wide-size target.

## Fixtures and cross-checks

- Arrow reader fixtures come from `uni/src/test/resources/arrow/pyarrow/make_reader_fixtures.py` (pyarrow 26.0.1), each with a `.json` file of the values pyarrow sees. The vendored `generated_datetime` and `generated_nested` files hold date64 and fixed_size_list, which the reader rejects, so those types' coverage comes from the pyarrow fixtures.
- pyarrow shows Arrow buffer alignment only through `pa.memory_map`: `ipc.open_stream` on a Python file copies the buffers into its own memory, so their addresses say nothing about the bytes Uni wrote.
- CI reads Uni-written Parquet back with DuckDB and pyarrow (`uni/scripts/check-writer-with-*`). Known reader limits: pyarrow hides INTERVAL and geo min/max, DuckDB crashes on INTERVAL bounds and can't open BSON columns, and pyarrow reads FLBA(12) TIMESTAMP only when it fits 64 bits.
- Variant and geometry fixtures come from `uni/src/test/resources/parquet/duckdb/make_variant_geometry.sql`. DuckDB writes the GEOMETRY annotation only with `GEOPARQUET_VERSION 'V2'`, has no GEOGRAPHY type (edit the Iceberg metadata instead), and shreds VARIANT by default.
- Iceberg v3 fixtures come from `uni/src/test/resources/parquet/iceberg/make_iceberg_v3.py`: DuckDB writes Iceberg only through a REST catalog, so the script runs Iceberg's `RESTCatalogServer` test fixture on JDK 21 (JDK 25 fails in HadoopFileIO), and pre-creates each table's `metadata/` folder. pyiceberg can't write v3. Equality deletes are added by hand after DuckDB's commits.
- Regenerating Iceberg fixtures rewrites every fixture's UUIDs; copy only the fixture you changed.
- DuckDB's `iceberg_scan('<metadata.json>')` returns v3 `_row_id` and applies equality deletes, so use it to cross-check lineage and deletes. Uni hides reserved-ID columns.
