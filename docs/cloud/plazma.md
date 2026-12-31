---
description: Read and write MPC1 files, the column-oriented MessagePack format of PlazmaDB partitions, in pure Scala on the JVM, Scala.js, and Scala Native, with column projection over range reads from local files, HTTP, and object storage.
---

# MPC1 files

`wvlet.uni.cloud.plazma` reads and writes MPC1 files, the column-oriented MessagePack format of
PlazmaDB partitions. MPC1 stores MessagePack maps without a fixed schema, column by column. Each
column is its own compressed block of MessagePack values, one per row, so a reader fetches only the
columns it needs. It is pure Scala, so the same code runs on the JVM, Scala.js, and Scala Native.

## Write a file

Columns come from the rows. Each distinct key becomes a column. A row with an absent key or a nil
value stores nil in that column.

```scala
import wvlet.uni.cloud.plazma.*
import wvlet.uni.io.IOPath
import wvlet.uni.msgpack.spi.Value.*

val writer = MPC1.newWriter()
writer.addRow("time" -> LongValue(1700000000L), "user" -> StringValue("aina"))
writer.addRow("time" -> LongValue(1700000060L), "path" -> StringValue("/docs"))
writer.writeTo(IOPath.parse("part.mpc1"))
// or writer.toByteArray, or writer.writeTo(outputStream)
```

`writer.add(mapValue)` takes a row decoded as a MessagePack `MapValue`. Column names must be strings.

Blocks are gzip-compressed by default. `MPC1WriteOptions` sets the codec and the header metadata:

```scala
val options = MPC1WriteOptions
  .default
  .withCompression(MPC1Compression.GZIP)
  .withMetadata(MapValue(Map(StringValue("source") -> StringValue("import"))))
val tagged = MPC1.newWriter(options)
```

Other MPC1 readers always gunzip the column-name block, so keep GZIP for files that other tools
read. Uni reads both codecs. The writer holds the columns in memory until it writes the file, so
split large outputs into several files.

A lower gzip level writes faster and makes larger files: `withCompressionLevel(1)` is the fastest,
9 gives the smallest files, and the default is 6. Every gzip reader reads all levels.

## Read a file

Opening a file reads only its header and column names:

```scala
val file = MPC1.open("part.mpc1")
file.columnNames  // the columns, in file order
file.countRows()  // counted by scanning the smallest column

// Rows as MapValues; a column whose value is nil in a row is left out of that row
file.readRows().foreach(row => println(row.toJson))

// Only the columns you need: each column block is a separate range read
val users = file.readRows(Seq("time", "user")).toSeq

// One column, with NilValue for rows without a value
val times = file.readColumn("time").toSeq
```

## Read typed columns

`readColumn` builds a MessagePack `Value` per row. For columnar processing, the typed readers
decode a column into unboxed arrays. They return the column vectors of [Parquet](./parquet):
`LongColumn`, `DoubleColumn`, `BooleanColumn`, and `BinaryColumn`. Code that reads Parquet column
batches reads MPC1 columns too:

```scala
file.columnType("time") // MPC1ColumnType.LONG

val timeCol = file.readLongs("time")
timeCol.values    // Array[Long], one per row
timeCol.isNull(0) // true when the row is nil; timeCol.nullFlags is null when no row is nil

val prices  = file.readDoubles("price")  // floats, and integers widened to doubles
val active  = file.readBooleans("active")
val userCol = file.readStrings("user")   // userCol.getString(i)
val blobs   = file.readBinaries("blob")  // binaries, and strings as UTF-8 bytes
val atCol   = file.readTimestamps("at")  // MessagePack timestamps as nanoseconds since the epoch
atCol.getValue(0)                        // java.time.Instant, or null

// Every reader also takes a column index, in columnNames order
val first = file.readLongs(0)
file.columnType(0)
file.readColumn(0)
```

MPC1 has no schema, so `columnType` finds the type from the values without decoding them:

| `MPC1ColumnType` | Values | Reader |
|---|---|---|
| `LONG` | integers | `readLongs` |
| `DOUBLE` | floats, or floats and integers | `readDoubles` |
| `BOOLEAN` | booleans | `readBooleans` |
| `STRING` | strings | `readStrings` |
| `BINARY` | binaries, or binaries and strings | `readBinaries` |
| `TIMESTAMP` | MessagePack timestamps | `readTimestamps` |
| `NIL` | only nils, or no rows | any reader (every row is null) |
| `ANY` | arrays, maps, other extension values, or other mixes | `readColumn`, or a typed reader that nulls the other values |

MPC1 is schema-on-read. A typed reader takes the values of its type and returns null for every
other row, both nil rows and values of another type. `readLongs` on a column of `1, "x", 3`
returns `1, null, 3`. An unsigned 64-bit integer over `Long.MaxValue` is null for `readLongs`, and
`readDoubles` reads it. A timestamp outside the years 1678 to 2261 is null for `readTimestamps`;
`readTimestamps(name, TimeUnit.MICROS)` reads it, without its nanoseconds. Call `columnType` to pick the reader that keeps every value. For `ANY`
columns, use `readColumn`. Only a corrupt block fails, with an `MPC1Exception`.

`columnType` and each reader read the column block once. To find the type and decode the column
from one block read, call `MPC1Decoder` on the decompressed block:

```scala
val block = file.readColumnBlock(file.column("time").get)
MPC1Decoder.columnType(block) match
  case MPC1ColumnType.LONG => MPC1Decoder.decodeLongs("time", block)
  case _                   => ???
file.close()
```

## Read remote files

`MPC1.openUrl(url)` reads over HTTP range requests. `MPC1.openS3("s3://bucket/key")`,
`MPC1.openGcs("gs://bucket/key")`, and `MPC1.openAzure("az://container/key")` read from object
storage with the credential chains of [Object storage](./storage). For a projected read, they
fetch the header and then only the selected column blocks.

## Format

```text
c6 'M' 'P' 0a | header size (int32, big-endian) | header | column-name block | column block ...
```

The header is the MessagePack array `["MPC1", [codec or nil], metadata, 0]`, followed by the size
of every block in a variable-byte code. The column-name block lists the column names as MessagePack
strings. Each column block holds one MessagePack value per row. The writer compresses each block
separately.

## Platforms

Reading a file held in memory works on every platform, including browsers. Local paths, `openUrl`,
and the object store readers need the JVM, Scala Native, or Node.js. Writing gzip files needs a gzip codec, which
the JVM, Scala Native, and Node.js have. In browsers, write with `MPC1Compression.NONE`.
