---
description: Write and read Apache Arrow IPC streams and files in pure Scala on the JVM, Scala.js, and Scala Native, to exchange column batches with pyarrow, pandas, polars, Arrow JS, ADBC clients, and GPU engines such as cuDF without converting rows.
---

# Arrow IPC

`wvlet.uni.cloud.arrow` writes and reads [Apache Arrow IPC](https://arrow.apache.org/docs/format/Columnar.html#serialization-and-interprocess-communication-ipc)
streams and files from the column batches that [Parquet](./parquet) reads. A server can send
query results to Python (pyarrow, pandas, polars), Node.js (Arrow JS), and ADBC clients. Those
clients load the columns directly instead of decoding JSON rows. It is pure Scala with no
dependencies, so the same code runs on the JVM, Scala.js, and Scala Native.

A query engine can also exchange batches with GPU engines such as cuDF. Write batches for the GPU
to load, and read its results back.

## Write a stream

```scala
import wvlet.uni.cloud.arrow.Arrow
import wvlet.uni.cloud.parquet.Parquet

val in    = Parquet.open("events.parquet")
val bytes = Arrow.toStreamBytes(in.schema, in.readBatches())
in.close()
```

Each `ColumnBatch` becomes one Arrow record batch. Serve the bytes as `Arrow.StreamMediaType`
(`application/vnd.apache.arrow.stream`), and read them on the client:

```python
import pyarrow.ipc, polars
table = pyarrow.ipc.open_stream(body).read_all()   # or .to_pandas()
df = polars.read_ipc_stream(body)
```

```ts
import { tableFromIPC } from "apache-arrow";
const table = tableFromIPC(new Uint8Array(await response.arrayBuffer()));
```

For results too large to hold in memory, write batch by batch to an `OutputStream`:

```scala
import wvlet.uni.cloud.arrow.{Arrow, ArrowCompression, ArrowWriteOptions}

def send(path: String, out: java.io.OutputStream): Unit =
  val in = Parquet.open(path)
  try
    val w = Arrow.newStreamWriter(
      out,
      in.schema,
      ArrowWriteOptions.default.withCompression(ArrowCompression.ZSTD)
    )
    try
      in.readBatches().foreach(w.write)
      w.close()
    catch
      case e: Throwable =>
        w.abort()
        throw e
  finally in.close()
```

`close()` writes the end-of-stream marker and closes the output. When a write fails, call `abort()`
and fail the response. Readers accept a stream that ends between batches, so a stream that you
close after a failure looks like a complete, shorter result.

## Write a file

`Arrow.newFileWriter(out, schema)` and `Arrow.toFileBytes(schema, batches)` write the file format
(`.arrow`, also called Feather v2). A file is a stream with a footer that lists every batch, so
readers such as `pyarrow.ipc.open_file(path)` and `polars.read_ipc(path)` can seek to any batch.

## Write from your own vectors

A query engine with its own column arrays can describe its output as an `ArrowSchema` and write
it as given, without Parquet types. `schema.toParquet` gives the field that each column's
`ColumnVector` takes. The vector uses your arrays without copying them:

```scala
import wvlet.uni.cloud.arrow.{ArrowField, ArrowSchema, ArrowTimeUnit, ArrowType}
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnVector.{DoubleColumn, LongColumn}

val schema = ArrowSchema(
  IndexedSeq(
    ArrowField("id", ArrowType.Int(64, true), nullable = false),
    ArrowField("ts", ArrowType.Timestamp(ArrowTimeUnit.MICROSECOND, Some("UTC")), nullable = false),
    ArrowField("score", ArrowType.FloatingPoint(64), nullable = true)
  )
)
val fields = schema.toParquet.fields

def toArrow(ids: Array[Long], ts: Array[Long], scores: Array[Double], nulls: Array[Boolean]) =
  val batch = ColumnBatch(
    ids.length,
    IndexedSeq(
      LongColumn(fields(0), ids, null),
      LongColumn(fields(1), ts, null),
      DoubleColumn(fields(2), scores, nulls) // true marks a null row; null means none
    )
  )
  Arrow.toStreamBytes(schema, Seq(batch), ArrowWriteOptions.default.withAlignment(64))
```

The output keeps your names, nullability, field and schema metadata, and time zones. GPU engines
read the stream directly, for example cuDF with `Table.readArrowIPCChunked`. This table shows the
vector that holds each Arrow type:

| Arrow type | Vector |
|:-----------|:-------|
| bool | `BooleanColumn` |
| int8 to int32, uint8 to uint32, date32, time32 | `IntColumn` |
| int64, uint64, timestamp and duration (any unit), time64 | `LongColumn` |
| float32, float64 | `FloatColumn`, `DoubleColumn` |
| utf8, binary, fixed_size_binary, float16 | `BinaryColumn` |
| large_utf8, large_binary, utf8_view, binary_view | `BinaryColumn` |
| decimal of precision up to 18, decimal32, decimal64 | `LongColumn` of unscaled values |
| decimal above precision 18 | `BinaryColumn` of big-endian unscaled values |
| null | `IntColumn` with every row null |
| list, map, struct | `ListColumn`, `MapColumn`, `StructColumn` |

`interval(month_day_nano)` throws `ArrowException` when you create the writer. So do fields that
Arrow or Parquet doesn't allow, such as a struct with no fields or a map with a nullable key.

## Read a stream or a file

`Arrow.openStream(in)` reads the schema when it opens. `readBatches()` then gives one
`ColumnBatch` per record batch, as the bytes arrive:

```scala
import wvlet.uni.cloud.arrow.ArrowStreamReader

def totalRows(in: java.io.InputStream): Long =
  val r: ArrowStreamReader = Arrow.openStream(in)
  try r.readBatches().map(_.numRows.toLong).sum
  finally r.close()
```

`Arrow.openFile(path)` reads a `.arrow` file through its footer. It also takes bytes or any
`ByteSource`, as `Parquet.open` does, and gives `numBatches` and `readBatch(i)` for random access.

- The batches hold the vectors that `reader.schema.toParquet` describes, as in
  [Write from your own vectors](#write-from-your-own-vectors). `getValue` gives Scala values, such
  as a `BigDecimal` for a decimal or an `Instant` for a UTC timestamp in milliseconds,
  microseconds, or nanoseconds.
- The reader decompresses ZSTD and LZ4 bodies.
- The reader supports the types that the writer writes, except `interval(month_day_nano)`. A column of another type, such as date64,
  large_list, or a dictionary-encoded column, throws `ArrowException` when the reader opens.
- One record batch can hold up to 2 GB in its body, and up to 2 GB of values per string or binary
  column, also for large_utf8 and view columns. Views that share a value are copied per row. A batch that needs over 512 MB for such
  copies or for unused compressed data throws `ArrowException`.
- Corrupt data throws `ArrowException`. A stream that ends between batches reads as the batches it
  holds. When you need a complete result, check `sawEndOfStream`.
- cuDF exports decimals at a fixed precision of 18 or 38. Reapply your precision after reading.

## Types

`ArrowSchema.fromParquet(schema)` returns the Arrow schema that a writer writes:

| Parquet column | Arrow type |
|:---------------|:-----------|
| BOOLEAN | bool |
| INT32, INT64, INT(8/16/32/64, signed or not) | int8 to int64, uint8 to uint64 |
| FLOAT, DOUBLE, FLOAT16 | float32, float64, float16 |
| STRING, ENUM, JSON | utf8 |
| BYTE_ARRAY, BSON, GEOMETRY, GEOGRAPHY | binary (WKB for the geo types) |
| FIXED_LEN_BYTE_ARRAY(n) | fixed_size_binary(n) |
| UUID | fixed_size_binary(16) with the `arrow.uuid` extension |
| DATE | date32 |
| TIME(MILLIS), TIME(MICROS/NANOS) | time32(ms), time64(us/ns) |
| TIMESTAMP(unit), UTC-adjusted | timestamp(unit, "UTC") |
| TIMESTAMP(unit), not UTC-adjusted | timestamp(unit) with no time zone |
| INT96 | timestamp(ns, "UTC"). Years outside 1677 to 2262 fail |
| INTERVAL | interval(month_day_nano) |
| DECIMAL(p, s) | decimal128(p, s), or decimal256 above precision 38 |
| UNKNOWN | null |
| LIST, repeated fields | list |
| MAP | map |
| other groups | struct |

- OPTIONAL fields are nullable.
- Strings are always plain utf8, so pandas gets `object` or `string` columns, not `category`.
- A VARIANT column throws `ArrowException` when you create the writer.
- A decimal with more digits than its declared precision throws `ArrowException`, since readers such
  as pyarrow reject it. Null rows are not checked.
- A batch that doesn't fit the schema throws `ArrowException` before the writer writes any of its
  bytes. Examples are a missing column, a null in a required column, and a value outside an int8
  column.

## Options

`ArrowWriteOptions.default` writes uncompressed record batches, which many readers load without a
copy.

| Option | Effect |
|:-------|:-------|
| `withCompression(ArrowCompression.ZSTD)` | ZSTD buffers. `withCompression(ArrowCompression.ZSTD, 9)` sets a level from 1 to 22 |
| `withCompression(ArrowCompression.LZ4_FRAME)` | LZ4 frame buffers |
| `withBinaryAsString(true)` | BYTE_ARRAY columns without a logical type as utf8, for files from Hive or Impala |
| `withMetadata(map)` | Custom metadata of the schema |
| `withAlignment(64)` | Starts every message body and buffer on a 64-byte boundary, as the Arrow spec recommends for SIMD and GPU readers. The default is 8 |

The writer stores a buffer uncompressed when compression doesn't make it smaller.
