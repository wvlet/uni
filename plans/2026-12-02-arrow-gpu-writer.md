# Arrow IPC for GPU engines: Arrow schemas and 64-byte alignment

## Goals

- Wvlet's GPU executor (cudf-java) can take host batches as Arrow IPC instead of building device columns value by value, and can return results the same way.
- This PR: the writer takes an Arrow schema directly, so an engine with its own vectors does not have to describe its columns as Parquet; and buffers can be aligned to 64 bytes.
- Next PR (separate): an Arrow IPC reader for the stream and file formats, so cuDF results come back through `Table.writeArrowIPCChunked`.

## Background

- The writer (#1155) was built to deliver results to pyarrow, polars, and Arrow JS, so it takes a `ParquetSchema` and `ColumnBatch`es. Every `ColumnVector` carries a `ParquetField`.
- #1155's plan assumed Arrow sits only at end-user boundaries, while Wvlet workers keep the engine's own vector format. Sending data from the engine to the GPU is a new use. In that hop the reader can use buffers in place, which is why alignment now matters.
- Wvlet's engine has its own `Batch`/`Vec` types: unboxed `Array[Int]`, `Array[Long]`, `Array[Double]`, and `Array[Boolean]` nulls. Wrapping numeric vectors, and byte-backed string vectors, in `ColumnVector`s copies nothing. Strings held as `String`s and `BigDecimal` decimals are encoded once, which is still far cheaper than the boxed builders.
- Wvlet already converts `ColumnBatch` to `Batch` at its Parquet scan boundary. If the reader returns `ColumnBatch`es, that conversion serves GPU results too.
- Today Wvlet moves host data to the GPU with cudf-java's boxed builders (`ColumnVector.fromBoxedInts` and similar), one value at a time. cudf-java reads Arrow IPC natively.
- Buffers are padded to 8 bytes now. The Arrow spec recommends 64, to match SIMD widths and cache lines, and readers can then use the buffers in place with no realignment.

## Design

Lane: Standard. It adds public API (writer overloads, an option, and a schema mapping).

User flow:
- An engine builds an `ArrowSchema` of `ArrowField`s, using the existing public `ArrowType` cases.
- `ArrowSchema.toParquet` gives the matching fields. The engine wraps its arrays in `ColumnVector`s with those fields (`IntColumn(field, values, nulls)`), with no copying.
- It calls `Arrow.newStreamWriter(out, arrowSchema, options)`, or `toStreamBytes`/`newFileWriter`/`toFileBytes` with an `ArrowSchema`. Everything else (checks before any bytes are written, `abort()`) works as for Parquet schemas.
- On the GPU side, `Table.readArrowIPCChunked` loads the stream. cudf's IPC reader takes only the stream format; the `.arrow` file format is for other readers.
- cuDF has no float16, time-of-day, interval, or decimal256 columns. Those types remain writable for other readers, and Wvlet casts them before the GPU hop (it uses none of them today).

Decisions:
- The `ArrowSchema` overloads sit next to the `ParquetSchema` ones. The `ParquetSchema` path is unchanged.
- `ArrowSchema.toParquet` maps each `ArrowType` to the Parquet column whose vector holds its values:
  - int8 to int32 and date32 go in an `IntColumn`. int64, uint64, and timestamps of any unit (seconds included) go in a `LongColumn`.
  - Decimals of precision up to 18 go in a `LongColumn` of unscaled values, as Wvlet keeps them. Above 18 they go in a `BinaryColumn` of big-endian bytes, for both decimal128 and decimal256.
  - list, map, and struct use their own vector types.
  - `interval(month_day_nano)` is rejected, naming the column, before any bytes are written: Parquet INTERVAL holds milliseconds, so no vector carries the nanoseconds. Tests check this rejection.
- The output schema is the caller's `ArrowSchema`, exactly as given: names, nullability, field and schema metadata, and any timestamp time zone (not only "UTC"). The Parquet fields only tell the writer how to read the vectors.
- Extension types (such as `arrow.uuid`) pass through as field metadata. Types `ArrowType` does not have yet (large_utf8, duration, dictionary, string views) are out of scope.
- Alignment: `ArrowWriteOptions.withAlignment(64)`, with the default staying 8. The value must be 8 or 64. Body buffers and the metadata padding follow it, so every message body, and every buffer inside it, starts on a 64-byte boundary in both formats.
- Tests:
  - Round-trip each type through the test reader on all platforms, built from an `ArrowSchema`.
  - Check offsets at 64-byte alignment.
  - Extend the pyarrow check script with an Arrow-schema sample that has a non-UTC time zone and 64-byte alignment.
- Docs: a "Write from your own vectors" section and an alignment row in `docs/cloud/arrow.md`, a row in `for-ai-agents.md`, and the plugin skill digest with a version bump.

## Alternatives and Why Not?

- **An Arrow-native vector type (`ArrowVector`).** It would duplicate `ColumnVector`, and the reader would then need a second conversion path in Wvlet. `ColumnVector` already wraps the same arrays without a copy.
- **Make Wvlet build `ParquetSchema`s itself.** It works today, but it loses time zones and Arrow field metadata, and it makes the engine reason in Parquet terms for a non-Parquet path.
- **64-byte alignment by default.** It adds up to 56 bytes of padding per buffer for small batches, which matters little but changes the bytes every current user gets. Opt-in keeps #1155's output stable.
- **Arrow C Data Interface.** Not needed: cudf-java reads IPC.
