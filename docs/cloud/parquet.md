---
description: Read and write Apache Parquet files in pure Scala on the JVM, Scala.js, and Scala Native. Read from local files, byte arrays, or HTTP Range requests into case classes, Map[String, Any] rows, JSON, or column vectors, and write from case classes, maps, or JSON.
---

# Parquet

`wvlet.uni.cloud.parquet` reads and writes [Apache Parquet](https://parquet.apache.org/) files. It is written
in Scala with no other dependencies, so the same code runs on the JVM, Scala.js (Node.js and
browsers), and Scala Native, and it brings in no Hadoop or native libraries. It reads local files,
byte arrays, files on any HTTP server that supports Range requests, and objects in S3, R2, GCS,
MinIO, or Azure Blob Storage. It writes case classes, maps, and JSON records to local files, byte arrays, or object storage.

```scala sbt
resolvers += "wvlet" at "https://repo.wvlet.org/maven2"
libraryDependencies += "org.wvlet.uni" %% "uni" % "__UNI_VERSION__"
```

## Quick start: case classes in and out

Define a case class that `derives Weaver`, then write it to Parquet and read it back. You don't
declare a schema or add annotations:

```scala
import wvlet.uni.cloud.parquet.{Parquet, ParquetSchema}
import wvlet.uni.weaver.Weaver

case class Address(city: String, zip: Option[String]) derives Weaver
case class Customer(id: Long, name: String, emails: Seq[String], address: Option[Address])
    derives Weaver

val customers = Seq(
  Customer(1, "aina", Seq("aina@example.com"), Some(Address("Tokyo", Some("100-0001")))),
  Customer(2, "leo", Seq.empty, None)
)

Parquet.write("customers.parquet", customers)                 // schema derived from Customer
val loaded: Seq[Customer] = Parquet.readAs[Customer]("customers.parquet")
// loaded == customers
```

`Option` fields become OPTIONAL columns, `Seq` becomes a LIST, and a nested case class becomes a
group. `ParquetSchema.of[Customer]` shows the derived schema. DuckDB, Spark, and pandas can read
the file. To keep the file in memory, for example in a browser, write it with
`Parquet.writeBytes(customers)` and read it with `Parquet.readAs[Customer](bytes)`.

## Reading rows into case classes

```scala
import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.weaver.Weaver

import java.time.Instant

case class Event(id: Long, userName: String, ts: Instant, tags: Seq[String]) derives Weaver

val events: Seq[Event] = Parquet.readAs[Event]("events.parquet")
```

The reader matches columns to fields by name, the way [Weaver](../core/weaver) matches JSON keys.
A `user_name` column fills a `userName` field. Optional columns map to `Option[A]`, lists to
`Seq[A]`, maps to `Map[K, V]`, and groups to nested case classes. The reader skips columns without a
matching field, and fields without a column take their default values.

| Parquet type | Scala field |
|---|---|
| INT32, INT64, FLOAT, DOUBLE, BOOLEAN | `Int`, `Long`, `Float`, `Double`, `Boolean` |
| STRING, ENUM, JSON | `String` |
| TIMESTAMP (millis, micros, nanos), INT96 | `Instant` |
| DATE | `java.time.LocalDate`, or `String` in ISO-8601 (`2026-01-31`) |
| TIME (millis, micros, nanos) | `java.time.LocalTime`, or `String` in ISO-8601 (`12:34:56`) |
| DECIMAL | `BigDecimal` |
| UUID | `String` or `java.util.UUID` |
| BYTE_ARRAY without a logical type | `Array[Byte]`, or `String` with `withBinaryAsString(true)` |

Hive, Impala, and other older writers store strings without the STRING annotation. To read
them as strings, use `ParquetReadOptions.default.withBinaryAsString(true)`.

## Reading rows as maps

When you don't know the schema ahead of time, or don't want to declare a case class, read each
row as a `Map[String, Any]` from column name to value:

```scala
val eventRows: Seq[Map[String, Any]] = Parquet.readRows("events.parquet")
eventRows.foreach { row =>
  val ts = row("ts") // an Instant
}
```

Values keep their Parquet types, such as `Instant` for TIMESTAMP, `LocalDate` for DATE, and
`BigDecimal` for DECIMAL. Lists become `Seq`, maps become `Map`, and groups become nested maps. A
null value is `null`. Use `readRows` rather than `readAs[Map[String, Any]]`, which loses these
types.

### Rows as JSON

`readJson` returns each row as a `JSONObject`. Call `toJSON` on each one to write JSON lines:

```scala
Parquet.readJson("events.parquet").foreach(json => println(json.toJSON))
// {"id":1,"userName":"leo","ts":"2026-01-31T12:34:56Z","tags":["a","b"]}
```

### Variant and geospatial columns

DuckDB, Spark 4, and Iceberg format version 3 write VARIANT columns. Uni reads each value as a
plain Scala value. An object becomes a `Map[String, Any]`, an array becomes a `Seq[Any]`, and a
scalar becomes its usual type. Shredded and unshredded variants read the same. `readAs` reads a
variant into a field of type `Any`, and `readJson` writes it as JSON.

GEOMETRY and GEOGRAPHY columns read as their WKB bytes (`Array[Byte]`). The schema's logical
type keeps the coordinate reference system, so a geospatial library can decode the bytes. Uni
doesn't write variant or geospatial columns.

## Opening a file

`Parquet.open` reads the footer, which holds the schema and row group metadata. The reader then
reads column data one row group at a time.

```scala
import wvlet.uni.cloud.parquet.{ParquetFile, ParquetReadOptions}

val file: ParquetFile = Parquet.open("events.parquet")
try
  println(file.schema)  // message schema { optional int64 id ... }
  file.numRows          // Long
  file.rowGroups        // row counts, sizes, and column statistics
  file.columnStatistics // per column: value and null counts, sizes, min, and max
  val opts = ParquetReadOptions.default.withColumns("id", "ts")
  file.readAs[Event](opts).foreach(println)
finally
  file.close()
```

`withColumns` reads only the named columns and fetches nothing for the others. A dotted name such
as `"address.city"` reads one field of a struct, and the struct comes back with only the selected
fields.

`Parquet.open` also accepts an `Array[Byte]` or a `ByteSource`. To open the same file many times
without parsing its footer again, keep `file.metadata` and pass it to `Parquet.open(path, metadata)`.
The footer must come from the same unchanged file.

## Reading column vectors

`readRowGroup(i)` returns row group `i` as one `ColumnBatch`, and `readBatches` returns the
batches of every row group in order. Each column is a `ColumnVector` that stores primitive values
unboxed. Reading vectors is faster than decoding rows.

```scala
import wvlet.uni.cloud.parquet.ColumnVector.*

val batch = file.readRowGroup(0)
batch.column("id") match
  case ids: LongColumn =>
    var sum = 0L
    for i <- 0 until ids.size do
      if !ids.isNull(i) then sum += ids.getLong(i)
  case _ =>
```

Vector types: `BooleanColumn`, `IntColumn`, `LongColumn`, `FloatColumn`, `DoubleColumn`,
`BinaryColumn` (`getString`, `getBytes`), `ListColumn`, `MapColumn`, and `StructColumn`.
`getValue(i)` returns any row as a Scala value with its logical type applied, and `batch.row(i)`
returns a whole row as a `Map[String, Any]`.

To bound memory, set a batch size. `readBatches` then returns batches of at most that many rows:

```scala
val batches = file.readBatches(ParquetReadOptions.default.withBatchSize(10000))
```

### Verifying page checksums

`withVerifyChecksums(true)` checks the CRC stored in each page header. A page whose bytes don't
match fails with a `ParquetException` that names the column. The check is off by default
for reads. Iceberg [compactions, row updates, and row deletes](iceberg.md#compacting-tables) check
the pages they read on their own. Every read checks Iceberg delete files and
[Delta checkpoints](delta.md):

```scala
val checked = Parquet.readRows("events.parquet", ParquetReadOptions.default.withVerifyChecksums(true))
```

## Reading over HTTP

Parquet keeps its footer at the end of the file. The reader fetches the footer with a Range
request, then fetches only the column chunks it needs:

```scala
val remote = Parquet.openUrl("https://example.com/data/events.parquet")
```

`openUrl` uses the synchronous [HTTP client](../http/client) on the JVM, Scala Native, and
Node.js. In browsers, use the asynchronous API:

```scala
import wvlet.uni.rx.Rx

val rows: Rx[Seq[Event]] = Parquet
  .openUrlAsync("https://example.com/data/events.parquet")
  .flatMap(_.readAllAsync[Event]())
```

`readRowGroupAsync`, `readBatchesAsync`, `readAllRowsAsync`, and `readJsonAsync` work the same
way. The server must answer Range requests with `206 Partial Content` and allow them through CORS.
Uni's own server does this with [StaticFiles](../http/server#static-files).

## Reading browser files

In browsers, `BlobSource` reads a `Blob` or a `File`, such as one the user selected, slice by
slice. Opening a large file reads only its footer:

```scala skip
import wvlet.uni.cloud.parquet.{BlobSource, Parquet}

val rows: Rx[Seq[Event]] = Parquet
  .openAsync(BlobSource(file, file.name))
  .flatMap(_.readAllAsync[Event]())
```

`BlobSource.ofOpfs(path)` returns an `Rx` of a source for a file in the
[origin private file system](../core/filesystem#origin-private-file-system), where a page can keep
downloaded Parquet files across reloads. In a dedicated worker, `BlobSource.ofOpfsSync` opens the file for synchronous reads, so
`Parquet.open` and the synchronous readers work there.

## Reading and writing in S3, GCS, and Azure Blob

`Parquet.openS3` reads from AWS S3 and S3-compatible stores (Cloudflare R2, MinIO), and
`Parquet.openGcs` from Google Cloud Storage, with ranged reads through
[Object Storage](./storage):

```scala
import wvlet.uni.cloud.storage.{ObjectStore, S3Config}

val fromS3 = Parquet.openS3("s3://my-bucket/events.parquet")
val fromR2 = Parquet.openS3(
  "s3://my-bucket/events.parquet",
  S3Config.r2("<account-id>").withCredentials("<key-id>", "<secret>")
)
// Application Default Credentials: a service-account key, gcloud login, or the metadata server
val fromGcs = Parquet.openGcs("gs://my-bucket/events.parquet")
```

To write, pass an object store upload stream to `newWriter`. The file appears when the writer
closes. If the writer fails, or you call `abort()`, the store discards the upload:

```scala
val store  = ObjectStore.s3()
val writer = Parquet.newWriter[Event](store.newOutputStream("s3://my-bucket/out.parquet"))
writer.write(Event(1, "aina", Instant.now(), Seq("a")))
writer.close()
```

For Azure Blob Storage, use `Parquet.openAzure` with `az://container/key` URIs. See
[Azure Blob Storage](./storage#azure-blob-storage) for its config. In browsers, use
`openS3Async`, `openGcsAsync`, or `openAzureAsync`. They need explicit credentials or a bucket
that allows anonymous reads, and a CORS rule for the page.

## Filtering rows

`withFilter` returns only the rows that match a `ParquetFilter`, as Spark and DuckDB do with
pushed-down predicates. The reader skips row groups whose column statistics can't match:

```scala
import wvlet.uni.cloud.parquet.ParquetFilter.*

val recent = ParquetReadOptions.default
  .withFilter(col("ts") >= Instant.parse("2026-01-01T00:00:00Z") && col("country") === "JP")
file.readAs[Event](recent)
```

The filter applies to `readAs`, `readRows`, `readJson`, `readBatches`, `readRowGroup`, and their
async variants. Put the most selective condition first in a chain of `&&`.

- **Nulls.** As in SQL, a comparison with null is unknown. The reader keeps a row only when the
  whole filter is true. Use `col("x").isNull` or `isNotNull` to match nulls.
- **Negation.** `!filter` keeps the rows for which the filter is false. A null value stays unknown,
  so `!(col("x") === 1)` drops the rows whose `x` is null. Add `|| col("x").isNull` to keep them.
  NaN matches no comparison, so it matches every negated one.
- **Literals** convert to the column's type only when no precision is lost. A filter that Uni
  can't evaluate exactly fails when the read starts and names the column. Examples are an unknown
  column, a list or map column, and a literal of the wrong type.
- **Decimals** of any precision compare exactly with a `BigDecimal`, an integer, or a decimal
  string such as `"0.05"`.
- **Times.** A TIME column compares with a `LocalTime` or an ISO string such as `"09:30:00"`.
- **Nested columns.** A dotted name such as `col("address.city")` names a field inside structs.
- **Set membership.** `col("x").isIn(values)` keeps the rows whose value is one of the literals,
  like SQL `IN`, and `!col("x").isIn(values)` is `NOT IN`. `Long` values test INT32, INT64, and
  DATE columns; for whole numbers in another column, such as a DECIMAL, pass a `Seq[Any]`.
- **Custom sets.** For INT32, INT64, and DATE columns, a query engine can pass its own
  `ParquetFilter.IntegerSet`, such as the Bloom filter of a hash join. Negate only an exact set: a
  false positive of a negated Bloom filter drops a row that matches.

```scala
import wvlet.uni.cloud.parquet.ParquetFilter.*

val stores = ParquetReadOptions.default.withFilter(col("store_id").isIn(3L, 4L, 10L))
val others = ParquetReadOptions.default.withFilter(!col("country").isIn("JP", "US"))
```

`withRowGroupFilter` skips the row groups and dataset files that can't match. It returns the rows
of the other row groups unchanged:

```scala
val hint = ParquetReadOptions.default.withRowGroupFilter(col("country") === "JP")
file.selectRowGroups(hint) // the row groups a read with this filter opens
```

## Reading rows by position

When you already know which rows you want, for example from your own index, pass their positions.
They count from 0 over the whole file:

```scala
val hits = ParquetReadOptions.default.withColumns("country").withRowPositions(Seq(7L, 120_034L))
file.readRows(hits) // at most two rows, in the file's order
```

- **Order.** Rows come in the file's order, each once. The order of the positions, and repeated
  positions, make no difference. An empty list gives no rows.
- **Range.** A position that is not a row of the file fails when the read starts.
- **With a filter**, a row must be at one of the positions and also match the filter.
- **Cost.** Row groups and pages without a wanted row are not decoded. From local files, most of
  their bytes are not read either. Over HTTP and from object stores, the selected columns of a row
  group are fetched whole. Columns that may decode to more than 1 GiB in a row group, and strings
  encoded as DELTA_BYTE_ARRAY, are decoded for the whole row group.
- **One file only.** Datasets refuse positions, since they can have many files.

## Reading a dataset of files

Spark, Hive, Trino, DuckDB, and Athena usually write many files under one folder or bucket
prefix, split into `key=value` folders such as `dt=2026-11-20/country=JP/part-0.parquet`.
`Parquet.dataset` lists the files and reads them as one table. The root is a local directory, or an
`s3://`, `gs://`, `az://`, or `azure://` prefix:

```scala
import wvlet.uni.cloud.parquet.ParquetFilter.*
import java.time.LocalDate

case class Visit(id: Long, user: String, dt: LocalDate, country: String) derives Weaver

val ds = Parquet.dataset("s3://my-bucket/visits/")
try
  ds.files            // every file found, with its partition values
  ds.partitionColumns // dt, country
  ds.schema           // the files' columns, then the partition columns

  val recentJP = ParquetReadOptions
    .default
    .withFilter(col("dt") >= "2026-11-15" && col("country") === "JP")
  ds.selectFiles(recentJP)                   // the files this read opens
  val visits = ds.readAs[Visit](recentJP).toSeq
finally ds.close()
```

- **Partitions.** Each `key=value` folder becomes a column after the files' columns. A filter on
  partition columns skips the files that can't match without opening them.
- **Columns without footers.** `ds.schema` reads the footer of every file. For an Iceberg or Delta
  table, `ds.declaredSchema` gives the columns from the table's metadata without opening a data
  file. It is `None` for other datasets, and for a Delta table with a column type that Uni can't
  write.
- **Partition types.** A dataset that `Parquet.writeDataset` wrote reads its partitions back with
  their types. For other data, partition values are strings unless you declare a type:

  ```scala
  import wvlet.uni.cloud.parquet.{ParquetDatasetOptions, ParquetType}

  val typed = Parquet.dataset(
    "s3://my-bucket/visits/",
    ParquetDatasetOptions.default.withPartitionType("dt", ParquetType.DATE)
  )
  // Filters on dt now take LocalDate (or an ISO date string)
  ```

- **Folders without partitions.** `ParquetDatasetOptions.default.withHivePartitioning(false)`
  reads the files alone, and ignores `key=value` folder names.
- **Columns across files.** The reader matches columns by name. A column added in newer files
  reads as null in older ones. Numeric types widen when no value can change: INT32 to
  INT64 or DOUBLE, FLOAT to DOUBLE, and decimals of the same scale to the larger precision. Other
  differences, such as INT64 and DOUBLE, fail the read. `withStrictSchema(true)` makes a read fail
  instead when the files it opens differ in a column's name, type, or nullability.
- **Which files.** The reader reads every file below the root, except names that start with `_` or
  `.`, such as `_SUCCESS` and `_temporary/`. `withFileExtension(".parquet")` keeps only Parquet
  files in mixed folders. In a local dataset, the reader follows links to folders and Windows
  junctions, but skips a link to a folder that contains the link.
- **Glob patterns and file lists.** The root can be a glob pattern, as in DuckDB and Spark:
  `Parquet.dataset("s3://my-bucket/visits/dt=2026-11-{19,20}/country=JP")`.
  `Parquet.dataset(Seq(path1, path2))` reads exactly those files.
- **Cached footers.** An application that already keeps parsed footers, such as a query engine's
  cache, passes `withFooterReader(file => ...)`, and the dataset asks it for each footer instead
  of parsing the file again.
- **Stores.** For R2, MinIO, or other credentials, pass a store, which the dataset leaves open:
  `Parquet.dataset(ObjectStore.s3(S3Config.r2("<account-id>")), "s3://my-bucket/visits/")`.

### Delta Lake and Iceberg tables

`Parquet.dataset` also reads table formats. A root with `_delta_log/` reads as a
[Delta Lake table](./delta). A root with `.metadata.json` files in `metadata/` reads as an
[Apache Iceberg table](./iceberg), with deletes applied. Both support time travel.

## Writing a dataset

`Parquet.writeDataset` writes rows into `key=value` folders that `Parquet.dataset` reads back, as
DuckDB's `COPY ... TO 'dir' (FORMAT parquet, PARTITION_BY (dt, country))` or Spark's `partitionBy`
does. The root is a local directory, or an `s3://`, `gs://`, `az://`, or `azure://` prefix:

```scala
import wvlet.uni.cloud.parquet.{ParquetDatasetWriteOptions, ParquetWriteMode}

val day     = LocalDate.parse("2026-11-20")
val visits  = Seq(Visit(1L, "aina", day, "JP"), Visit(2L, "leo", day, "US"))
val options = ParquetDatasetWriteOptions.default.withPartitionBy("dt", "country")
val written = Parquet.writeDataset("s3://my-bucket/visits/", visits, options)
// dt=2026-11-20/country=JP/part-3f9a01c2-5b7e-4d21-9c60-8a1f2e3d4c5b-00000.parquet, ...
written.foreach(f => println(s"${f.path} ${f.partitions} ${f.numRows} rows"))
```

For rows that arrive over time, `Parquet.newDatasetWriter[Visit](root, options)` returns a writer
with `write`, `writeAll`, `close`, and `abort`. `newDatasetRecordWriter` takes maps or JSON, and
`newDatasetBatchWriter` takes `ColumnBatch`es.

- **Partition columns** must be top-level STRING, INT32, INT64, DATE, or TIME columns (no TIME in
  Iceberg and Delta tables). They become folder names and are left out of the files.
- **Write modes.** `withMode` sets what happens when the root already holds data files.
  `ErrorIfExists`, the default, fails. `Append` adds files. `Overwrite` replaces the dataset.
  `OverwritePartitions` replaces only the partitions that the write touches. It compares INT32,
  INT64, and TIME partitions by value, so writing hour 1 also replaces files under `hour=01`. The
  writer deletes old files only after it writes every new file. A local write that would replace
  files behind a link to a folder, or behind a Windows junction, fails and keeps the old files. The
  dataset path itself may be a link.
- **Failures.** When the write fails, or you call `abort()`, the writer deletes every file of the
  write. If only a later step fails, such as deleting a replaced file or writing `_SUCCESS`, the new
  files stay and the error names the file.
- **Root files.** The writer adds `_common_metadata`, which holds the schema and partition types,
  and an empty `_SUCCESS` marker. To leave them out, use `withWriteCommonMetadata(false)` or
  `withWriteSuccessMarker(false)`.
- **File sizes and memory.** `withMaxRowsPerFile(n)` and `withMaxFileSize(bytes)` start a new file
  at the limit. With many partitions, sort rows by the partition columns first, or set a smaller
  `withRowGroupSize`. File settings such as the codec go in `withWriteOptions(...)`.

### Sorting within partitions

`withSortBy` sorts each partition's rows before they are written, as Spark's
`sortWithinPartitions` or DuckDB's `ORDER BY` before `COPY` does. Sorted files have tight row group
min and max values, so a filter on a sort column skips most row groups:

```scala
val byUser = ParquetDatasetWriteOptions
  .default
  .withPartitionBy("dt")
  .withSortBy("user", "id")
Parquet.writeDataset("s3://my-bucket/visits-by-user/", visits, byUser)
```

For a descending order, pass `ParquetSortKey.desc("id")`. Add `.withNullsFirst(true)` to put nulls
before every value.

Sort columns are top-level primitive columns other than the partition columns. The writer holds a
partition's rows in memory until it closes. If the writer logs that it wrote a partition early,
raise `withMaxBufferedBytes`.

### Writing with async I/O

In browsers, and in code that must not block, `Parquet.writeDatasetAsync` writes a dataset to S3,
GCS, or Azure Blob with the stores' async calls only:

```scala
import wvlet.uni.cloud.parquet.WrittenFile
import wvlet.uni.rx.Rx

val done: Rx[Seq[WrittenFile]] = Parquet.writeDatasetAsync(
  "s3://my-bucket/visits/",
  visits,
  ParquetDatasetWriteOptions.default.withPartitionBy("dt", "country")
)
```

`Parquet.newDatasetWriterAsync[A](store, root, options)` returns an `Rx` of a writer with `write`,
`flush`, `writeAll`, `close`, and `abort`. The writer builds each file in memory and uploads it
with one put. In browsers, the bucket's CORS rules must allow `PUT` and `DELETE`, besides `GET`.

### Writing Iceberg tables

`withTableFormat(ParquetTableFormat.Iceberg)` writes a dataset as an Apache Iceberg table. Each
`Append` commits a snapshot atomically. To delete or update rows, compact, or change the schema,
use `Iceberg`. See [Writing Iceberg tables](./iceberg#writing-iceberg-tables).

## Writing case classes

`Parquet.write` writes a collection of case classes. The schema comes from the type. You can
write any case class that `derives Weaver`, including one you already use for JSON or RPC:

```scala
Parquet.write("events.parquet", Seq(Event(1, "aina", Instant.now(), Seq("a"))))
```

To write rows one at a time, for example from an iterator too large to keep in memory, open a
writer and close it when you are done. `close()` writes the footer, and the file is readable only
after that:

```scala
import wvlet.uni.control.Control

Control.withResource(Parquet.newWriter[Event]("events.parquet")) { w =>
  w.write(Event(1, "aina", Instant.now(), Seq("a")))
  w.write(Event(2, "leo", Instant.now(), Seq.empty))
}
```

`Parquet.writeBytes(rows)` returns the file as an `Array[Byte]`, and `Parquet.newWriter[A](out)`
writes to any `java.io.OutputStream`. Both work on every platform, including browsers.

### Schemas from case classes

`ParquetSchema.of[A]` shows the schema a writer derives:

| Scala field | Parquet column |
|---|---|
| `Int`, `Long`, `Short`, `Byte` | INT32, INT64, INT32 with INT(16), INT32 with INT(8) |
| `Float`, `Double`, `Boolean` | FLOAT, DOUBLE, BOOLEAN |
| `String`, `Char`, enums | STRING |
| `Array[Byte]` | BYTE_ARRAY |
| `Instant` | TIMESTAMP(MICROS, UTC), without nanoseconds |
| `LocalDate` | DATE |
| `LocalTime` | TIME(MICROS), not adjusted to UTC, without nanoseconds |
| `UUID` | UUID (FIXED_LEN_BYTE_ARRAY(16)) |
| `BigDecimal` | DECIMAL(38, 18) by default |
| `Option[A]` | an OPTIONAL column. Other fields are REQUIRED |
| `Seq[A]`, `List[A]`, `Set[A]`, `Array[A]` | LIST (the standard 3-level layout) |
| `Map[K, V]` | MAP |
| a nested case class | a group |

Recursive types and nested `Option[Option[A]]` have no Parquet layout, so the writer rejects
them. You can set a narrower DECIMAL type for all `BigDecimal` fields, or for one field by its
path. A value that doesn't fit is an error. The writer never rounds it:

```scala
import wvlet.uni.cloud.parquet.ParquetWriteOptions

val opts = ParquetWriteOptions.default
  .withDecimal(18, 4)               // every BigDecimal field
  .withDecimal("price", 10, 2)      // one field (use "order.price" inside a nested case class)
```

### Records with an explicit schema

When rows are not case classes, build a schema and use a record writer. `write` accepts a
`Map[String, Any]`, a JSON object string, a `Seq` of values in schema order, a JSON array string,
or a parsed `JSONObject` or `JSONArray`:

```scala
import wvlet.uni.cloud.parquet.{ParquetSchema, ParquetType}

val schema = ParquetSchema
  .builder("event")
  .required("id", ParquetType.INT64)
  .optional("name", ParquetType.STRING)
  .optional("tags", ParquetType.list(ParquetType.STRING))
  .optional("price", ParquetType.decimal(10, 2))
  .build()

Control.withResource(Parquet.newRecordWriter("records.parquet", schema)) { w =>
  w.write(Map("id" -> 1, "name" -> "aina", "tags" -> Seq("a", "b")))
  w.write("""{"id": 2, "name": "leo", "price": "12.50"}""")
  w.write(Seq(3, "kai", Seq.empty, BigDecimal("1.5")))
  w.write("""[4, null, ["x"], null]""")
}
```

Missing columns are null, and the writer ignores keys without a column. A TIMESTAMP column takes
an `Instant`, an ISO-8601 string, or epoch milliseconds. A DECIMAL column takes a number or a
string. Use strings in JSON for exact decimal values. A row that does not fit the schema throws a
`ParquetException` that names the column. The writer skips that row and stays usable.
`ParquetType` lists the other column types.

### Column batches

Code that already holds columns can write them without building rows. `Parquet.newBatchWriter`
takes `ColumnBatch`es, the same batches that `readBatches` returns. You can write a batch from one
file to another unchanged, unless it has an INT96 timestamp column, which Uni reads but doesn't
write. This example copies two columns of a file:

```scala
val source  = Parquet.open("events.parquet")
val idsOnly = source.schema.select("id", "ts")
Control.withResource(Parquet.newBatchWriter("ids.parquet", idsOnly)) { w =>
  source.readBatches(ParquetReadOptions.default.withColumns("id", "ts")).foreach(w.write)
}
source.close()
```

To build vectors by hand, use the `ColumnVector` constructors with the schema's fields. Values are
physical, as when reading. A TIMESTAMP is a `Long` in its unit, a DATE is days in an `IntColumn`,
and strings are UTF-8 bytes in a `BinaryColumn` with offsets.

### File layout and options

The writer uses dictionary encoding and stores column statistics, so readers can skip row groups.
It also stores page CRCs, which a reader can [verify](#verifying-page-checksums).

```scala
import wvlet.uni.cloud.parquet.format.CompressionCodec

val tuned = ParquetWriteOptions.default
  .withCompression(CompressionCodec.LZ4_RAW)
  .withRowGroupSize(64L * 1024 * 1024) // default 16 MiB
  .withPageSize(512 * 1024)            // default 1 MiB
  .noDictionary()
```

The row group size counts the data buffered in memory: finished pages after compression, and the page
being filled and the dictionary of each column before it. Small row groups let a reader skip more
data by statistics and give more threads work. Large ones, such as 128 MiB, are better for files that
one thread reads from an object store, since each row group adds requests.

Narrow columns can fit many millions of rows in one row group. `withRowGroupRows(n)` also ends a row
group at `n` rows, so engines that split a file by row group get enough parts. The row group ends at
the row limit or at the size, whichever comes first. There is no row limit by default.

Compression is SNAPPY by default, with UNCOMPRESSED (`noCompression()`), LZ4_RAW, ZSTD, and GZIP.
ZSTD gives the smallest files. `withCompression(CompressionCodec.ZSTD, 9)` sets its level, from 1
to 22. GZIP takes levels 1 to 9, 6 by default: a lower one writes faster and makes larger files. It
uses the platform's zlib, so browsers cannot write it.

On the JVM and Scala Native, batch writers encode columns on several threads.
`withParallelism(n)` sets the thread count, and `withParallelism(1)` keeps a write on the calling
thread. In a browser, a file output stream keeps the whole file in memory until `close()`.

## From TypeScript

The npm package `@wvlet/uni` holds the same reader and writer, compiled with Scala.js. TypeScript
and JavaScript code can use them without a Scala toolchain. The package has its own type
declarations and needs no WebAssembly or native add-on.

```sh
npm install @wvlet/uni
```

```ts
import { openParquet, writeParquet } from "@wvlet/uni/parquet";

const bytes: Uint8Array = writeParquet(
  [{ id: 1n, name: "apple", at: new Date() }],
  [
    { name: "id", type: "int64", optional: false },
    { name: "name", type: "string" },
    { name: "at", type: "timestamp-micros" },
  ],
  { compression: "snappy" },
);

// A Uint8Array or ArrayBuffer, a Blob or File, a local path (Node.js), or an http(s) URL
const file = await openParquet(bytes);
const rows = await file.readRows({ columns: ["id", "name"] });
for await (const batch of file.batches()) {
  const ids = batch.column("id").values; // BigInt64Array
}
```

- INT64 is `bigint`, other numbers are `number`, decimals are strings, and timestamps are `Date`
  by default. To read epoch values without loss, pass `{ timestamps: "bigint" }`.
- `writeParquet` takes `{ name, type, optional? }` columns, where `type` is a name such as
  `"int64"`, or `{ decimal: { precision, scale } }`, `{ list: T }`, `{ map: { key, value } }`, or
  `{ struct: [...] }`. Columns are optional unless they say `optional: false`.
- Files carry a [checksum (CRC)](#verifying-page-checksums) of each page. To check them on read, pass
  `{ verifyChecksums: true }` to `readRows` or `batches`, of a file or a dataset. A damaged page
  then fails with an `Error` that names the column. To write files without checksums, pass
  `{ writeChecksums: false }`.
- In browsers, the bundler must leave out the Node.js built-ins `os`, `path`, and `zlib`. Vite does
  this by default. With webpack, set `resolve.fallback: { os: false, path: false, zlib: false }`.

### Datasets from TypeScript

`openDataset` reads a [dataset](#reading-a-dataset-of-files) by its root, a glob, or a list of
files. The root is a local directory in Node.js, or an `s3://`, `gs://`, or `az://` prefix.
`writeDataset` and `newDatasetWriter` write a dataset split into `key=value` folders. Object store
reads and writes use async calls, so they work in browsers and in Node.js. In Node.js, finding
credentials with the default chain may make blocking calls.

```ts
import { openDataset, writeDataset } from "@wvlet/uni/parquet";

const storage = { s3: { region: "us-east-1" } }; // Node.js: the default credential chain

await writeDataset(
  "s3://bucket/events/",
  [{ id: 1n, country: "JP", dt: "2026-11-20" }],
  [
    { name: "id", type: "int64", optional: false },
    { name: "country", type: "string" },
    { name: "dt", type: "date" },
  ],
  { partitionBy: ["dt"], mode: "overwrite-partitions", storage },
);

const ds = await openDataset("s3://bucket/events/", { storage });
ds.partitionColumns; // ["dt"], read back as a DATE from _common_metadata
const filter = [["dt", ">=", "2026-11-15"], ["country", "in", ["JP", "US"]]];
await ds.files({ filter }); // the files the filter keeps, with their partition values
for await (const batch of ds.batches({ filter, columns: ["id", "dt"] })) {
  // one row group at a time, partition columns last
}
ds.close();
```

- A filter is a condition `[column, op, value]`, an array of conditions (AND), or an array of
  arrays of conditions (OR of ANDs), written as in PyArrow. The operators are `=`, `!=`, `<`,
  `<=`, `>`, `>=`, `in`, `not in`, `is null`, and `is not null`.
- `openDataset` options `hivePartitioning: false` and `strictSchema: true` do what
  `withHivePartitioning(false)` and `withStrictSchema(true)` do in Scala.
- Write modes are `"error-if-exists"` (the default), `"overwrite"`, `"append"`, and
  `"overwrite-partitions"`.
- `sortBy` sorts each partition's rows, as [`withSortBy`](#sorting-within-partitions) does: pass column names, or
  `{ column, descending, nullsFirst }`.
- `storage` holds the settings for each scheme: `s3`, `gcs`, and `azure`. Each has a region or an
  endpoint, and credentials or `anonymous`. Pass `storage` on every call. Without credentials,
  Node.js uses the same default chains as Scala. Browsers have no default chain, so pass
  credentials there.
- In browsers, every value in `storage` is visible to the page's users. Hand the page short-lived
  credentials, such as STS session credentials, a SAS token, or an OAuth access token, scoped to
  the data it needs. Buckets need CORS rules that allow GET. Writes also need PUT and DELETE.

For browser pages that only read files and need a small bundle,
[hyparquet](https://github.com/hyparam/hyparquet) is a good choice.

## What is supported

- **Encodings**: PLAIN, RLE and bit-packing, dictionary, the DELTA encodings, and
  BYTE_STREAM_SPLIT, in data pages v1 and v2.
- **Compression**: UNCOMPRESSED, SNAPPY, GZIP, ZSTD, LZ4_RAW, LZ4 (Hadoop framing), and BROTLI,
  on every platform. On the JVM, if you add [snappy-java](https://github.com/xerial/snappy-java)
  to your dependencies, SNAPPY pages decode with its native library. To keep the Scala decoder, set
  the system property `wvlet.uni.snappy.useSnappyJava=false`.
- **Types**: all physical types and the logical types listed above, nested lists, maps, and
  structs, VARIANT, GEOMETRY and GEOGRAPHY (as WKB), and the legacy list and map layouts.

Not supported: modular encryption, the LZO codec, and the ALP encoding. The writer does not
produce data page v2, the DELTA encodings, page indexes, or bloom filters, and does not compress
with BROTLI.

## When to use another library

On the JVM, [parquet-java](https://github.com/apache/parquet-java) and
[Apache Arrow](https://arrow.apache.org/) read and write Parquet with vectorized readers and
writers tuned over many years, and [DuckDB](https://duckdb.org/) queries Parquet with SQL. They are
good choices for heavy analytics, very large files, and features such as page indexes and bloom
filters. Choose Uni when you need Parquet on Scala.js or Scala Native, from a browser
over HTTP, or with no dependencies beyond Uni.
