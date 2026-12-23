# Data formats

This page owns the rules shared by Uni's readers and writers (Parquet, Iceberg, Delta, MPC1, Weaver codecs) and how their test fixtures are made. User-facing behavior is in [`docs/cloud/`](../docs/cloud/) and [`docs/core/weaver.md`](../docs/core/weaver.md).

## Readers and writers

- A typed reader of a schema-on-read format (MPC1) returns null for a value of another type, as it does for nil; only corrupt bytes throw. One stray value must not abort a whole query.
- `ColumnOrder` is the one definition of value order, for statistics and sort keys alike.
- `LocalDate` and `LocalTime` have shared Weavers on every platform. Other `java.time` types exist only in the JVM-only `JvmWeaver` and otherwise are written as `{}` and fail to read back. Never read an unsupported type as null: an `Option` field would become None, and a read-modify-write such as `Iceberg.updateRows` would store it. A new shared one follows the `LocalDate` pattern and checks what Scala.js's `java.time` provides ([Platforms](platforms.md#scalajs)).
- An operation that rewrites or deletes rows based on what it read (`Iceberg.compactTable`, `updateRows`, `deleteRows`) reads with `verifyChecksums`, since the new files get valid CRCs and hide the damage. Parquet delete files and Delta checkpoints are always verified, as deletion vectors are. A new operation that rewrites data files does the same.
- The Parquet reader treats every count in the footer and page headers as hostile:
  - Before a value count sizes a buffer, it checks the count against the bytes that can hold it, for example 8 bytes per PLAIN INT64 or 4 per BYTE_ARRAY length.
  - Encodings that legally expand (RLE levels, dictionary indices, DELTA, codec output) count against `ParquetReadOptions.maxDecodedBytes`, which defaults to 2 GiB per column. The reader checks a page's level, value, scratch, and decompressed bytes against it before it allocates them.
  - The budget also covers what `Assembly` allocates per level entry (a value slot, a null flag, and Int indexes), through `ColumnChunkCursor.assemblyWidth`. A change to Assembly's per-entry arrays updates that width, or a few bytes of RLE null list elements can fill the heap.
  - Decode work has no cap of its own. It is bounded by the value counts the footer declares, and per input byte by what a valid all-null page costs, which no cap may break. A hostile list column must cost no more per byte than that.
  - Chunk ranges are checked as `length > size - offset`, never `offset + length > size`, and against the file size whenever it is known: from opening the file, or from `DatasetFile.size` (listing, Iceberg, Delta). A new `DatasetFile` source gives the exact size or -1.
  - Thrift lists and maps count toward the struct depth limit.
  - A new decoder or encoding path adds its scratch bytes to `ValueDecoder.scratchBytesPerValue`, and a crafted test to `MalformedPageTest` ([`HostileInput`](../uni/src/test/scala/wvlet/uni/cloud/parquet/HostileInput.scala) builds such pages).
- Iceberg reads match columns and struct fields by field ID in one place, `ParquetDataset.byFieldId`, which renames the footer's schema elements. `asTable` then gives each file's field the table's struct fields before files are merged, so a dropped field can't show, or fail the merge with an old type. A file whose IDs are all known never falls back to names: an unknown struct field ID is a dropped field.
- Iceberg and Delta reads, Iceberg appends, and Delta writes run in browsers through the `...Async` methods; the other `Iceberg.*` operations and `IcebergRestCatalog` are synchronous and run on the JVM, Native, and Node.js. Searching `uni/.js` for "iceberg" finds nothing, because browser support comes through shared async code.

### Delta reads

- `DeltaColumns` maps a data file's footer to the table's names, at any depth: by name ignoring case, by physical name, or by field ID. `ParquetDataset.withTableNames` applies it before anything else reads the footer, as `byFieldId` does for Iceberg. Partition values and statistics are under physical names in both mapping modes.
- `DeltaStats` leaves out any bound that isn't sure to hold. Writers cut timestamps to milliseconds, so a max gets 999 microseconds more. They cut strings to 32 characters, and the U+FFFD that Spark appends to a cut max sorts below characters beyond U+FFFF, so such a max is taken as every string with that prefix. Floats (NaN) and decimals (JSON numbers) have null counts only.
- A dataset's `tableFields` need column indexes in schema order (`ParquetDataset.schemaOf`), since file skipping finds a column's statistics by index.

## Delta writes

`DeltaWrite` (`cloud/delta`) is a third table mode of `DatasetWriterCore`, beside plain files and Iceberg, and commits through the same `IcebergWrite.Step` machine, so the sync and async writers share it.

- A commit is `_delta_log/{version:020d}.json`, created with `Step.Create`: `ObjectStore.putIfAbsent` on S3, GCS, and Azure, and on local disks a temp file published with `FileSystem.moveIfAbsent` (a hard link). Never write a commit with create-then-write: a crash leaves an empty version that no retry can replace and every reader fails on. Iceberg's metadata creates go through the same local path.
- S3 at a custom endpoint may ignore `If-None-Match`, so a Delta write there needs `S3Config.conditionalWrites`. `DatasetWriterCore.checkConditionalWrites` runs before any request for `ParquetTableFormat.Delta`, and before the load for `Auto`.
- Losing a version: an append retries after the commits that landed, up to `IcebergWrite.MaxAttempts`. A commit with `protocol` or `metaData` fails the write; so does any `add`/`remove` for `Overwrite`, and for `OverwritePartitions` one in a replaced partition or on a path the write removes (`remove.partitionValues` is optional). A lost create of version 0 fails. `verify` finds an ambiguous create by the commit's `txnId`.
- The writer loads the log with `DeltaLog.replay(forWrite = true)`: files with deletion vectors are kept and the reader's protocol check is skipped, since `DeltaWrite.checkWritable` decides instead. Its allowlist is reader features `SupportedReaderFeatures`, and writer versions 1-2 or 7 with `appendOnly`, `invariants` (none set), `timestampNtz`, `vacuumProtocolCheck`, `typeWidening`, and `deletionVectors`. Add a feature only after reading what the protocol asks writers to do for it.
- Deletion vectors: a live file is the pair (`path`, `DeltaLog.uniqueId` of its descriptor), never the path alone; replay and the checkpoint state share `DeltaLog.fileKey`. Spark's DELETE commits `add(p, new DV)` before `remove(p, old DV)`, and a checkpoint holds tombstones beside live adds, so path-keyed replay loses live files. Checkpoint `remove` rows never cancel checkpoint adds. A `remove` copies the `add`'s `deletionVector` object unchanged: without it, readers keep the old file live and its rows come back. Uni writes no deletion vectors.
- New tables are `1/2`, or `3/7` with `timestampNtz` when a column is TIMESTAMP_NTZ. Only `delta.appendOnly` and non-`delta.*` properties are accepted at create, so the configuration never claims a feature the protocol lacks.
- Data files are Hive-style folders without the partition columns. `add.path` is the relative path percent-encoded once more (`DeltaWrite.uriPath`), because readers decode it. Partition columns are string, integer, long, or date (the dataset writer's partition kinds).
- `add.stats` comes from the footer statistics (`ColumnStatistics`) of top-level primitive columns. Timestamp bounds are milliseconds: min rounds down and max up. TIMESTAMP_NTZ, decimal, boolean, and binary columns get null counts only.
- No schema changes. A schema check compares Spark types without nullability (`DeltaSchema.shape`); an optional column can't go into a NOT NULL one.

### Delta checkpoints

- `CommitState.afterCommit` writes a classic single-file checkpoint when the landed version is a multiple of `delta.checkpointInterval` (default 10). It runs after the commit is confirmed, in the sync `close` and the async `commit`, and each recovers its error with a warning (`afterCommitFailed`). Never put it inside `run()`: an error there starts `verify`, and a failed `verify` reports a committed write as failed.
- The state is the loaded base plus this commit's actions when the commit landed at `base.version + 1`, and the log read again with the version pinned otherwise, so another writer's later commit never enters it. `DeltaLog.logState` re-reads the fetched log into whole actions (`LogState`, keyed by path and deletion-vector ID, with `txn` from checkpoints too), only when the next version is due a checkpoint or for the pinned re-read, so most writes never hold a second copy of the log. In the async writer, `afterCommit()` is called inside the Rx, because the fast path builds the checkpoint before its first step. Dropping a field of an `add` (above all `deletionVector`) would change the table for every reader.
- Rows follow Spark's checkpoint schema (`DeltaCheckpoint.Schema`, INT32 for protocol versions and deletion-vector `offset`/`sizeInBytes`), with `dataChange = false`. Tombstones stay while within `delta.deletedFileRetentionDuration`; a value that doesn't parse, or a `remove` without `deletionTimestamp`, keeps them.
- The checkpoint is a `Step.Create` (put-if-absent): an existing one for the version is another writer's, and the step stops. `_last_checkpoint` is a plain `Step.Put`, skipped when the listed hint names a newer version; a hint that doesn't parse counts as absent. Readers treat it as a hint, and `DeltaLog.plan` ignores it.
- No V2 or multi-part checkpoints, and no `stats_parsed`. V2 needs the `v2Checkpoint` feature, which would lock older readers out. CI reads a table whose commits before the checkpoint are deleted (`delta-checkpoint` in `check-writer-with-duckdb.sh`).

## Untrusted input

- Every decoder checks a declared output size against its input before allocating (`DecodeBounds.checkExpansion`: Snappy 32x, LZ4 256x, DEFLATE 1032x, zstd 32768x). Brotli has no useful bound, so it, zstd, and gzip start sizes past `DecodeBounds.EagerAllocation` (1 MiB) small and grow as bytes decode. A forged header then costs only what the input really decodes to.
- gzip and DEFLATE take a `maxSize` (`Gzip.decompress(data, maxSize)` on every platform). Pass the size you expect, or `Inflate.maxSizeOf(length)`, never no limit. Decoding into a fixed buffer must also not allocate per gzip member or LZ4 frame: thousands of empty members are a few KB.
- Decoder entry points check their input range with `DecodeBounds.checkRange` (`length > size - offset`, never `offset + length > size`), because Native's reads are unchecked. `spec/lean/UniSpec/DecodeBounds.lean` proves the form.
- `JSONScanner` rejects arrays and objects nested deeper than `JSONScanner.MaxDepth` (512) with `TooDeepNesting`. The scanner itself never recurses, but `toJSON`, Weaver, and every reader of table metadata or catalog responses do, and a `StackOverflowError` escapes `NonFatal`. Keep a new JSON entry point behind the scanner.
- `YAMLParser` is recursive descent, so it counts levels itself (`YAMLParser.MaxDepth`, 512 nested nodes) in `parseBlockNode` and `parseFlowCollection`. A new recursive parse path goes through `nested`. `YAMLResolver` applies the same limit to resolved values, since chained aliases can each pass the parser's check and still nest thousands of levels. `maxAliasNodes` bounds their total size.
- `CodecAllocationTest` (JVM) bounds each decoder's allocation by `ratio x input + 32 MiB` for corrupt bytes and sizes up to 2 GiB. A new decoder joins it and `CodecFuzzTest`'s wide-size target.

### Streaming RPC frames

- `RPCFrame` (`http/rpc`) is a contract between peers of different versions. Any change that an existing reader would refuse needs a new media type, offered after the ones clients already list.
- `text/event-stream` stays first in the client's `Accept`: servers without binary frames read only the first type.
- Only an error or end frame ends a stream. A body that stops without one was cut and must fail, never complete.
- A frame's MessagePack goes through `MessagePack.checkNestingDepth` before the weaver, which also covers a user's own weaver that recurses without `WeaverContext.newChild`.
- `RPCFrameDecoder` refuses a frame over `maxStreamValueBytes` from its header, and its buffer grows only as bytes arrive. How the body is split into reads must not change the result (`RPCFrameTest` fuzzes this).

### Metadata and row files

Files from a bucket are input from whoever can write to it. A crafted file fails with the reader's exception (`ParquetException`, `MPC1Exception`, `MessageException`, `CloudException`); it must not loop on a declared count, recurse without a limit, or let a sum of sizes wrap around.

- Avro (Iceberg manifests): schema and value nesting stop at `Avro.MaxDepth` (128), which also ends a record that contains itself. A block count of a type that takes at least one byte can't exceed the bytes left; zero-width items (null, `fixed` 0, records of those) share a budget of `MaxZeroWidthItems` per file.
- MessagePack: arrays and maps nest at most `MessageException.MaxNestingDepth` (512) deep in `unpackValue`, the JSON writers, and weavers. A weaver that reads the elements of an array or map takes their contexts from `WeaverContext.newChild`, which counts the levels, and never creates a `WeaverContext` for them (`newSibling` is for the same value, as in Option). Scanning the bytes first in `unweave` would cost 10–78% of the decoding time. A declared length never reserves more than the bytes left, skip counts are Longs, and `ReadCursor.skipBytes` checks the buffer bounds.
- XML responses nest at most `XmlReader.MaxDepth` (512) elements.
- MPC1 block sizes are checked one by one against the bytes left in the file; msgpack errors in headers, names, and columns become `MPC1Exception`.
- Delta deletion vectors (`DeltaDeletionVector`) share that decoder (`IcebergDeletes.bitmapPositions`), and the number of positions must equal the descriptor's `cardinality`. The log that gives `cardinality` is untrusted too, so the sum over a table is checked against `MaxDeletedRows` before anything is fetched or decoded, and positions stay below the `numRecords` of the file's `stats` when the log has it. An inline vector has no checksum.
- Row deletes are keyed by the resolved data file path. Delta fails when two live entries resolve to one path and either has a deletion vector: the later one would silently replace the other's deletes.
- Every deleted position, of either format, must be a row of the data file. `ParquetDataset.cache` checks this against the footer, since a log may lack `numRecords`, and an Iceberg manifest's `record_count` is untrusted. A position past the end usually means the deletes belong to another file, so skipping it would bring deleted rows back.
- Deletion vectors: positions must strictly increase (keys, runs, and values), a run stays inside its container, and the count stops at the delete file's `record_count`. Blob ranges use `offset > length - size`.
- Delta and Iceberg paths from metadata may not have a `.` or `..` segment after decoding (`ParquetDataset.checkedPath`). Such a segment could leave the table root, or switch buckets behind a proxy that normalizes a path-style URL.
- Each rule has a regression test with the attack input (`*HostileInputTest`, `IcebergDeletesHostileTest`, `DeltaDeletionVectorReadTest`, `XmlReaderTest`), and `ReaderFuzzTest` fuzzes Avro, Iceberg and Delta deletion vectors, and MPC1 in the nightly run.

## Fixtures and cross-checks

- Arrow reader fixtures come from `uni/src/test/resources/arrow/pyarrow/make_reader_fixtures.py` (pyarrow 26.0.1), each with a `.json` file of the values pyarrow sees. The vendored `generated_datetime` and `generated_nested` files hold date64 and fixed_size_list, which the reader rejects, so those types' coverage comes from the pyarrow fixtures.
- pyarrow shows Arrow buffer alignment only through `pa.memory_map`: `ipc.open_stream` on a Python file copies the buffers into its own memory, so their addresses say nothing about the bytes Uni wrote.
- CI reads Uni-written Parquet back with DuckDB and pyarrow (`uni/scripts/check-writer-with-*`). Known reader limits: pyarrow hides INTERVAL and geo min/max, DuckDB crashes on INTERVAL bounds and can't open BSON columns, and pyarrow reads FLBA(12) TIMESTAMP only when it fits 64 bits.
- Variant and geometry fixtures come from `uni/src/test/resources/parquet/duckdb/make_variant_geometry.sql`. DuckDB writes the GEOMETRY annotation only with `GEOPARQUET_VERSION 'V2'`, has no GEOGRAPHY type (edit the Iceberg metadata instead), and shreds VARIANT by default.
- Iceberg v3 fixtures come from `uni/src/test/resources/parquet/iceberg/make_iceberg_v3.py`: DuckDB writes Iceberg only through a REST catalog, so the script runs Iceberg's `RESTCatalogServer` test fixture on JDK 21 (JDK 25 fails in HadoopFileIO), and pre-creates each table's `metadata/` folder. pyiceberg can't write v3. Equality deletes are added by hand after DuckDB's commits.
- The Delta fixtures with column mapping (`mapped_name`, `mapped_id`, and the rows Spark reads in `mapped_expected.jsonl`) come from `make_delta_mapping.py`, which needs JDK 17 or 21.
- The Delta fixture with deletion vectors (`delta/dv`, and Spark's rows of each version in `dv_expected.jsonl`) comes from `uni/src/test/resources/parquet/delta/make_delta_dv.py`; its `all` mode also writes larger tables and a shallow clone, for comparing by hand. The protocol's JSON example of an inline vector holds an older bitmap format (magic 1681511376) that Uni refuses, so inline test vectors are built from the specified format.
- The `nested` fixture (`make_iceberg_nested.py`) changes struct fields inside a struct, a list, and a map; `nested_expected.json` holds the rows pyiceberg reads.
- Regenerating Iceberg fixtures rewrites every fixture's UUIDs; copy only the fixture you changed.
- `WriteSampleFiles` writes an Iceberg table for each partition transform. `check-iceberg-with-pyiceberg.py` recomputes the partition value of every row and compares filtered scans with full ones, and the DuckDB script checks pruned filters. A new transform or source type joins both. A wrong partition value loses rows only in other engines, so Uni's own tests can't show it.
- DuckDB's `iceberg_scan('<metadata.json>')` returns v3 `_row_id` and applies equality deletes, so use it to cross-check lineage and deletes. Uni hides reserved-ID columns.
