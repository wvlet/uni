# Arrow IPC reader

## Goals

- Wvlet's GPU executor can bring cuDF results back to the host as Arrow IPC (`Table.writeArrowIPCChunked`), instead of copying device columns value by value (`GpuTypes.toVec`).
- Uni reads what its own writer writes, and what pyarrow, polars, Arrow JS, and cuDF write within the same types, on the JVM, Scala.js, and Scala Native with no dependencies.
- Both formats: the stream format (sockets, HTTP bodies, cuDF) and the file format (`.arrow` files read through the footer).

## Background

- #1282 made the writer take an `ArrowSchema` and the `ColumnVector`s that `ArrowSchema.toParquet` describes. The reader is the inverse: the same mapping, read backwards, so a batch round-trips through write and read unchanged.
- Wvlet already converts `ColumnBatch` to its own `Batch` at its Parquet scan boundary, so `ColumnBatch` output needs no new conversion code in Wvlet.
- Arrow IPC data can come from the network, so a corrupt or hostile stream must fail with an error, not an out-of-bounds read or a huge allocation.
- The test reader (`ArrowTestReader`) stays test-only. It is the independent decoder checked against the `apache/arrow-testing` files, so it keeps checking the new reader too.

## Design

Lane: Standard. It adds public API.

User flow:
- A caller has an `InputStream` of a stream: a socket, an HTTP body, or the bytes cuDF wrote.
- `Arrow.openStream(in)` reads the schema right away; `reader.schema` is the `ArrowSchema` as written.
- `reader.readBatches()` iterates `ColumnBatch`es, one per record batch, and `close()` closes the input.
- For a file, `Arrow.openFile(path | bytes | ByteSource)`, with the same overloads as `Parquet.open`, reads the footer, then gives `schema`, `numBatches`, `readBatch(i)` (random access), and `readBatches()`.
- Each batch's vectors are typed by `reader.schema.toParquet`: the same vectors a writer of that schema takes, so `getValue` gives Scala values and Wvlet reads the arrays directly.
- A stream that ends without the end-of-stream marker reads as the batches it holds. `reader.sawEndOfStream` tells a caller that needs a complete result.
- Unsupported or corrupt input throws `ArrowException`, naming the column or offset.

Decisions:
- **Types: those `ArrowType` has**, which are the types the writer writes, plus two that cuDF can emit:
  - large_utf8 and large_binary (cuDF's large strings) are read as utf8 and binary when the data fits in int32 offsets. Over 2 GB, they throw an error naming the column.
  - decimal32 and decimal64, the newer Arrow bit widths, are read as `LongColumn`s. `ArrowType.Decimal` takes bit widths 32 and 64, and the writer writes them too, so they round-trip.
  - Other types are rejected when the schema is read, naming the column: large_list, string and binary views, dictionary encoding, duration, date64, unions, and fixed_size_list.
  - `interval(month_day_nano)` is rejected as well, matching the writer, since no vector holds it.
  - Widening the set later is additive.
- **cuDF decimals:** cuDF exports DECIMAL64 and DECIMAL128 with a fixed precision (18 or 38), not the column's declared one. Wvlet reapplies its own precision. Precision 38 arrives as a big-endian `BinaryColumn`, which Wvlet converts to `BigDecimal` or narrows to a long.
- **Values follow `toParquet` backwards:**
  - int8/int16 widen to `IntColumn`. uint32 and uint64 keep their bit patterns, as Parquet does.
  - Decimals of precision up to 18 become `LongColumn`s of unscaled values. Wider ones become big-endian `BinaryColumn`s.
  - Validity bitmaps become the `Array[Boolean]` null flags, or `null` when a column has no nulls.
- **Copies:**
  - Buffers are copied into JVM arrays once. A zero-copy view would need a new vector type, and the reader item explicitly chose `ColumnVector`.
  - Compressed bodies (ZSTD, LZ4_FRAME) are decompressed with Uni's codecs.
- **Offsets that don't start at 0** (sliced arrays from some writers) are rebased, and nested children are sliced to the referenced range with `ColumnVector.take`, widened from `private[parquet]` to `private[cloud]`.
- **Hardening:**
  - Every buffer, offset, length, and node count is checked against the message body before use.
  - Metadata and body lengths are capped at what fits in an array.
  - Nesting depth is bounded.
  - Big-endian data is rejected.
  - The limits are fixed: there is no `ArrowReadOptions` in v1, because no caller needs to tune them yet.
- **Legacy streams:** streams without the continuation marker (before Arrow 0.15) are rejected with a clear error. cuDF, pyarrow, polars, and Arrow JS all write the marker.
- **Tests:**
  - The reader decodes the vendored `arrow-testing` files that stay within the set (primitive, decimal, null, map, lz4, zstd) and must match their JSON.
  - `generated_datetime` (date64) and `generated_nested` (fixed_size_list) must fail with a message naming the column. The pyarrow script writes datetime and nested fixtures without those types, so time, timestamp, list, and struct keep golden coverage.
  - Every writer test round-trips through the reader on all three platforms.
  - Corrupt-input cases cover truncation, bad offsets, and oversize lengths.
  - A pyarrow script writes a few streams and files, with slices, compression, and nested types, for the JVM job to read back.
- **Docs:** a "Read" section in `docs/cloud/arrow.md`, the agent page row, and the skill reference, with a plugin version bump.

## Alternatives and Why Not?

- **An Arrow-native vector type for zero-copy reads.** It would need a second vector system and a second conversion in Wvlet. The copy costs little next to a host-to-device transfer, and it can come later as an additive API.
- **Read every Arrow type by widening (large_utf8 to utf8, date64 to timestamp).** The result would silently not round-trip, and cuDF doesn't need it now. A later PR can add types one at a time.
- **Read only the stream format.** cuDF needs only streams, but `.arrow` files are common from pyarrow and polars, and the footer reader is small.
