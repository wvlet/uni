---
description: Uni's cloud data modules in pure Scala for S3, R2, MinIO, Google Cloud Storage, and Azure Blob objects, Apache Parquet files and datasets, Apache Iceberg and Delta Lake tables, and Arrow IPC streams and files, with no Hadoop, iceberg-java, or cloud SDK, on the JVM, Scala.js, and Scala Native.
---

# Cloud data

The `wvlet.uni.cloud` packages read and write data in object storage, as Parquet files, and as
Iceberg or Delta Lake tables. They are part of the `uni` artifact and written in Scala. They don't
pull in Hadoop, iceberg-java, Avro, or the AWS, Google, or Azure SDKs. A service, a CLI, a Scala
Native binary, and a browser page can read a data lake with the same code.

| Page | Package | What it does |
|------|---------|--------------|
| [Object storage](./storage) | `wvlet.uni.cloud.storage` | Read, write, list, and presign objects in S3, R2, MinIO, Google Cloud Storage, and Azure Blob, with their credential chains |
| [Parquet](./parquet) | `wvlet.uni.cloud.parquet` | Read and write Parquet files and partitioned datasets, from and to case classes, maps, JSON, or column batches, with filters that skip files and row groups |
| [Iceberg tables](./iceberg) | `wvlet.uni.cloud.iceberg` | Read Apache Iceberg tables (format versions 1 to 3), and create, append to, delete and update rows in, compact, and alter them (versions 2 and 3) |
| [Iceberg REST catalogs](./iceberg-rest) | `wvlet.uni.cloud.iceberg` | Read, create, and write the tables of a catalog that speaks the Iceberg REST protocol |
| [Delta Lake tables](./delta) | `wvlet.uni.cloud.parquet` | Read and write Delta Lake tables, with time travel and typed partitions |
| [Unity Catalog](./unity-catalog) | `wvlet.uni.cloud.unity` | Browse the catalog, and read and write its tables with credentials that it vends |
| [Arrow IPC](./arrow) | `wvlet.uni.cloud.arrow` | Exchange column batches with pyarrow, pandas, polars, Arrow JS, ADBC clients, and cuDF as Arrow streams or files |
| [MPC1 files](./plazma) | `wvlet.uni.cloud.plazma` | Read and write MPC1 files, the column-oriented MessagePack format of PlazmaDB partitions, with column projection over range reads |

## A table in S3, end to end

This example writes case classes as an Iceberg table, appends to it, and reads back only the rows
that a filter matches. The first write creates the table. Spark, Trino, DuckDB, and pyiceberg can
read it too.

```scala
import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.parquet.ParquetFilter.col
import wvlet.uni.weaver.Weaver
import java.time.LocalDate

case class Order(id: Long, customer: String, dt: LocalDate, amount: Double) derives Weaver

val root    = "s3://my-bucket/warehouse/orders/"
val day     = LocalDate.parse("2026-11-20")
val asTable = ParquetDatasetWriteOptions
  .default
  .withTableFormat(ParquetTableFormat.Iceberg)
  .withPartitionBy("dt")

Parquet.writeDataset(root, Seq(Order(1L, "aina", day, 12.5)), asTable)
Parquet.writeDataset(
  root,
  Seq(Order(2L, "leo", day, 40.0)),
  asTable.withMode(ParquetWriteMode.Append) // one more snapshot
)

val table = Parquet.dataset(root)
val large =
  try table.readAs[Order](ParquetReadOptions.default.withFilter(col("amount") >= 20.0)).toSeq
  finally table.close()
// Seq(Order(2, leo, 2026-11-20, 40.0))
```

`ObjectStore.s3()` finds AWS credentials as the AWS SDK does, from environment variables, `~/.aws`
profiles and SSO, and the EC2, ECS, and EKS metadata services. `gs://` and `az://` roots work the
same way with Google and Azure credentials. See [Object storage](./storage).

## Platforms

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| Object storage | Yes | Yes | Yes | Yes, with `...Async` calls and CORS |
| Parquet files and datasets | Yes | Yes | Yes | Yes, async reads and writes |
| Iceberg reads, creates, appends, overwrites | Yes | Yes | Yes | Yes, async |
| Iceberg deletes, updates, compaction, schema changes | Yes | Yes | Yes | No |
| Delta Lake reads, creates, appends, overwrites | Yes | Yes | Yes | Yes, async |
| Arrow IPC writes and reads | Yes | Yes | Yes | Yes |

From TypeScript or JavaScript, the npm package `@wvlet/uni` reads and writes Parquet files and
datasets. See [Parquet from TypeScript](./parquet#from-typescript).

## Uni and other engines

Spark, Trino, Flink, DuckDB, pyiceberg, and delta-rs run most data lakes. Uni reads and writes the
same files and tables, so Uni and these engines work side by side. The engines fit cluster-scale
jobs, SQL over many tables, and catalog-owned tables. Uni fits the code around them, such as an API
server that reads a table, a job that appends results, a Scala Native CLI, or a browser page that
shows a Parquet file.

Uni has these limits:

- **Iceberg commits** go to Hadoop tables, which keep `metadata/vN.metadata.json` and need no
  catalog, and to tables in an [Iceberg REST catalog](./iceberg-rest). Uni has no client for Hive or
  SQL catalogs, but it can read their tables from the catalog's metadata file.
- **Iceberg partitions** that Uni writes are identity, `bucket`, `truncate`, `year`, `month`,
  `day`, and `hour` partitions. Tables with two partition fields on one column, or with a transform on
  a column type that [Partition transforms](./iceberg#partition-transforms) doesn't list, can be read
  and compacted but don't take appends.
- **Delta Lake** tables are read, created, appended to, and overwritten. Reads
  apply deletion vectors and column mapping, and Uni writes neither. Tables with features Uni
  doesn't support fail, and the error names the feature.
- **Encrypted** Iceberg tables and Parquet files aren't read.
- **Arrow** reads cover the types that Uni writes, except intervals. Date64, large_list, and dictionary-encoded
  columns fail, and the error names the column.
