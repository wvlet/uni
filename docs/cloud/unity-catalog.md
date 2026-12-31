---
description: List, read, and write tables governed by Unity Catalog (Databricks or open source) in pure Scala on the JVM, Scala Native, and Node.js. Reads cover Delta, Iceberg, and Parquet; writes cover managed Iceberg, external Delta, and external Parquet. Uses temporary credentials, with no Spark or Databricks SDK.
---

# Unity Catalog

[Unity Catalog](https://www.unitycatalog.io/) governs tables in Databricks workspaces and in the
open-source Unity Catalog server. `UnityCatalog` in `wvlet.uni.cloud.unity` talks to its REST API
(`/api/2.1/unity-catalog`). It lists catalogs, schemas, and tables, and opens a table with Uni's
readers:

- **Delta tables** are read with the [Delta reader](./delta), using short-lived storage
  credentials that Unity Catalog vends for the table.
- **Iceberg tables**, and Delta tables with UniForm Iceberg, are read through Unity Catalog's
  [Iceberg REST endpoint](./iceberg-rest) with the [Iceberg reader](./iceberg).
- **Parquet tables** are read as the Parquet files under the table's location.

It also creates and drops schemas and tables, and writes Iceberg tables and external Delta
and Parquet tables with credentials that Unity Catalog vends for writing. See [Writing tables](#writing-tables).

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| List catalogs, schemas, and tables, and read tables | Yes | Yes | Yes | No |
| Create, write, and drop tables | Yes | Yes | Yes | No |

## Reading a table

```scala
import wvlet.uni.cloud.unity.{UnityCatalog, UnityCatalogConfig}
import wvlet.uni.cloud.parquet.{ParquetFilter, ParquetReadOptions}
import wvlet.uni.log.LogSupport

object UnityExample extends LogSupport:
  def run(): Unit =
    val uc = UnityCatalog(
      UnityCatalogConfig()
        .withUri("https://dbc-1234abcd-5678.cloud.databricks.com")
        .withToken(sys.env("DATABRICKS_TOKEN"))
        .withS3Region("us-west-2")
    )
    try
      info(uc.listCatalogs().map(_.name))             // Seq(main, samples, ...)
      info(uc.listSchemas("main").map(_.name))        // Seq(default, sales, ...)
      info(uc.listTables("main", "sales").map(_.name)) // Seq(orders, customers, ...)

      val ds = uc.dataset("main.sales.orders")
      try
        val jp = ds.readRows(ParquetReadOptions.default.withFilter(ParquetFilter.col("country") === "JP"))
        info(s"${jp.size} orders from JP")
      finally ds.close()
    finally uc.close()
```

- Listings read every page that the server returns. `withPageSize(n)` sets `max_results` for each
  request.
- `getTable("main.sales.orders")` returns the table's `tableId`, `tableType`, `dataSourceFormat`
  (`DELTA`, `ICEBERG`, `PARQUET`, ...), `storageLocation`, `columns`, and `properties`.
  `tableExists(name)` checks whether the table exists.
- `dataset(name)` opens the current version. To read an older version, pass options:
  `ParquetDatasetOptions.default.withVersion(n)` for a Delta table, or `withSnapshotId(id)` for an
  Iceberg or UniForm table.
- The dataset closes the store it reads through when you close the dataset. Close the
  `UnityCatalog` when you are done with it.

## Authentication

| Method | Use it for |
|---|---|
| `withToken(token)` | A Databricks personal access token, or a bearer token for open-source Unity Catalog |
| `withOAuthM2M(clientId, secret)` | A Databricks service principal (OAuth machine-to-machine) |
| `noAuth` (default) | An open-source Unity Catalog server without authentication |

```scala
val m2m = UnityCatalog(
  UnityCatalogConfig()
    .withUri("https://dbc-1234abcd-5678.cloud.databricks.com")
    .withOAuthM2M(sys.env("DATABRICKS_CLIENT_ID"), sys.env("DATABRICKS_CLIENT_SECRET"))
)
```

- With OAuth M2M, the client gets a token from the workspace's `/oidc/v1/token` endpoint with
  scope `all-apis`. It sends the client ID and secret as HTTP Basic credentials. It gets a new token
  a minute before the old one expires, and once more when the server answers 401.
  `withOAuthTokenUri(uri)` and `withOAuthScope(scope)` change the endpoint and the scope.
- Tokens go only over HTTPS, or over plain HTTP to a loopback address. They never appear in
  `toString`, in logs, or in error messages.

### Open-source Unity Catalog

A local server needs only its URI. Its Iceberg REST endpoint is at `iceberg` instead of
Databricks' `iceberg-rest`:

```scala
val local = UnityCatalog(
  UnityCatalogConfig()
    .withUri("http://localhost:8080")
    .withIcebergPath("iceberg")
)
```

Tables at `file:` locations are read and written on the local file system, with no credential
request.

#### S3-compatible storage

Open-source Unity Catalog can govern tables on S3-compatible storage, such as MinIO or Ceph,
through an external location with an `endpoint`. It vends the location's endpoint, region, and
addressing style with the credentials, and Uni sends the requests there, never to AWS S3.

- The server vends keys only with `server.s3-compatible-storage.static-key-vending=static-key`,
  or with a `role_arn` on the storage credential. Under the default `endpoint-only`, it vends the
  endpoint alone, and reads and writes fail with `NoCredentials`: Uni doesn't sign your own keys
  for an endpoint that the server chose.
- A Delta write creates each log version only if it is absent. Some S3-compatible services ignore
  `If-None-Match`, so a Delta write to this storage fails with `Unsupported` unless you state that
  it honors it:

```scala
val onMinio = UnityCatalog(
  UnityCatalogConfig()
    .withUri("http://localhost:8080")
    .withS3ConditionalWrites(true)
)
```

## Temporary credentials

For a Delta or Parquet table, `dataset` asks Unity Catalog for read credentials
(`POST /temporary-table-credentials` with the table ID and the `READ` operation). It then reads
the table's files with them:

| Location | Credentials | Store |
|---|---|---|
| `s3://bucket/path` | `aws_temp_credentials` (session keys) | S3 |
| `gs://bucket/path` | `gcp_oauth_token` | Google Cloud Storage |
| `abfss://container@account.dfs.core.windows.net/path` | `azure_user_delegation_sas` | Azure Blob, as `az://container/path` |

- Five minutes before the credentials expire, the client asks for new ones. If the server sends
  no credentials then, the read fails with `NoCredentials`. The client never falls back to your
  own cloud credentials.
- The vended AWS keys don't include a region. Uni starts with `AWS_REGION` or your AWS profile, and
  if S3 answers that the bucket is in another region, sends the request again there. Set
  `withS3Region(region)` to save that first request; a region you set is never changed.
- When the server vends nothing at all, the table is read with the default store for its scheme,
  which uses your own cloud credentials. This never applies to
  [S3-compatible storage](#s3-compatible-storage), whose endpoint the server chooses. An `abfss://`
  table has no default store, so it can't be read without a vended SAS token.

On Databricks, credential vending must be turned on: the metastore needs **External data access**
enabled, and your principal needs the `EXTERNAL USE SCHEMA` privilege on the table's schema.
Databricks doesn't vend credentials for tables with row filters or column masks. In these cases
the server refuses the request, and `dataset` throws `CloudException` with code `AccessDenied` and
the server's reason.

## Iceberg and UniForm tables

Tables with `dataSourceFormat` `ICEBERG` (Databricks managed Iceberg), and Delta tables whose
`delta.universalFormat.enabledFormats` property includes `iceberg`, are read through Unity
Catalog's Iceberg REST endpoint. The catalog name is the warehouse, and the endpoint vends the
credentials. `uc.icebergCatalog("main")` returns that `IcebergRestCatalog` with the same
authentication, for anything else it offers. The `UnityCatalog` owns it and closes it.

## Writing tables

Which tables Uni writes depends on the table's format and type:

| Table | Write | How |
|---|---|---|
| Managed Iceberg (Databricks) | Yes | Through the Iceberg REST endpoint; a write creates the table when it is missing |
| External Delta | Yes | Data files plus one atomic commit to the table's Delta log |
| External Parquet | Yes | Plain Parquet files under the table's location |
| Managed Delta | No | External engines write these through catalog-managed commits, which Uni doesn't support |
| Delta with UniForm Iceberg | No | The Iceberg endpoint serves these read-only |
| Views, CSV, JSON, and other formats | No | |

A refused write fails before it writes any file. The error has code `Unsupported` and names the
table and its type.

### Iceberg tables on Databricks

A write to a missing table with `ParquetTableFormat.Iceberg` creates a managed Iceberg table from
the rows, in one commit. Writes to an existing `ICEBERG` table add a snapshot (`Append`) or
replace the rows (`Overwrite`):

```scala
import wvlet.uni.cloud.parquet.{ParquetDatasetWriteOptions, ParquetTableFormat, ParquetWriteMode}
import wvlet.uni.weaver.Weaver

case class Order(id: Long, country: String, amount: Double) derives Weaver

def load(uc: UnityCatalog, orders: Seq[Order], more: Seq[Order]): Unit =
  uc.createSchema("main", "lake")
  // Creates main.lake.orders as a managed Iceberg table
  uc.writeDataset(
    "main.lake.orders",
    orders,
    ParquetDatasetWriteOptions.default.withTableFormat(ParquetTableFormat.Iceberg)
  )
  uc.writeDataset(
    "main.lake.orders",
    more,
    ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
  )
```

- Each write commits atomically through the catalog, as described in
  [Iceberg REST catalogs](./iceberg-rest#writing-to-a-table).
- `newDatasetWriter`, `newDatasetRecordWriter`, and `newDatasetBatchWriter` stream rows, records,
  or column batches. Closing the writer commits.
- On Databricks, your principal needs `EXTERNAL USE SCHEMA` on the schema, plus `CREATE TABLE` to
  create a table and `MODIFY` to write one.
- Open-source Unity Catalog's Iceberg endpoint is read-only, so it refuses these writes.

### External Delta tables

Register a Delta table with `createTable(..., format = "DELTA", ...)`, or use one that Spark or
Databricks created, then write to it as to any table:

```scala
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.surface.Surface

def exportOrders(uc: UnityCatalog, orders: Seq[Order], more: Seq[Order]): Unit =
  uc.createTable(
    "main.sales.orders_delta",
    ParquetSchema.fromSurface(Surface.of[Order]),
    format = "DELTA",
    location = "s3://my-bucket/delta/orders",
    partitionBy = Seq("country")
  )
  // The first write to the empty location creates the Delta log
  uc.writeDataset("main.sales.orders_delta", orders)
  uc.writeDataset(
    "main.sales.orders_delta",
    more,
    ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)
  )
```

- The client checks the rows against the table's columns and uses its partition columns, as for
  Parquet tables below. Then the [Delta writer](./delta#writing-a-table) commits one version
  atomically: readers see the whole write or none of it.
- The first write to an empty location creates version 0 from the rows' schema and the table's
  partition columns. Open-source Unity Catalog registers a `DELTA` table on an empty location. If
  your server refuses to, write the table with `Parquet.writeDataset` first, then register it.
- A table whose Delta protocol needs features that Uni doesn't write fails before any file is
  written, and the error names the features. Tables with deletion vectors, which Databricks
  enables by default, take appends and overwrites.
- Unity Catalog's column list isn't changed by a write, and the table's schema never changes.

### External Parquet tables

Register the table at a location you choose with `createTable`, then write to it:

```scala
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.surface.Surface

def register(uc: UnityCatalog, orders: Seq[Order]): Unit =
  uc.createTable(
    "main.sales.orders_export",
    ParquetSchema.fromSurface(Surface.of[Order]),
    format = "PARQUET",
    location = "s3://my-bucket/exports/orders"
  )
  uc.writeDataset("main.sales.orders_export", orders)
```

- `createTable` sends `POST /tables` with `table_type` `EXTERNAL` and the schema's columns. On
  open-source Unity Catalog it is the only way to create a table. `partitionBy` names partition
  columns.
- Before writing, the client checks that the rows have the table's columns (names, order, and
  types). If they don't, the write fails before it writes anything, and the error names the first
  column that differs.
- Writes partition files by the table's partition columns (`dt=2026-12-19/` folders). A write
  that asks for other partition columns with `withPartitionBy` fails.
- `Append` adds files. `Overwrite` writes the new files, then deletes the old ones. This isn't
  atomic: until the write finishes, a reader can see old and new rows together. Use an Iceberg table when readers
  need atomic writes.

### Write credentials

Writes to Delta and Parquet tables ask for `READ_WRITE` credentials (`POST /temporary-table-credentials`).
Writes to Iceberg tables use the credentials that the Iceberg endpoint vends. Credentials are
refreshed five minutes before they expire, as for reads.

A write uses only vended credentials. When the server vends none, the write fails with
`NoCredentials` and never falls back to your own cloud credentials. Reads can fall back; writes
can't. A refused `READ_WRITE` request fails with `AccessDenied` and a hint to check `MODIFY` (and
`EXTERNAL USE SCHEMA` on Databricks).

### Dropping schemas and tables

- `dropTable(name)` removes an external table from the catalog, and its files stay.
- Dropping a managed table also deletes its data, so the client refuses unless you pass
  `dropTable(name, purge = true)`.
- `dropSchema(catalog, schema)` drops an empty schema. `force = true` drops its tables too.

## Errors

A failed call throws `CloudException` with the HTTP status, and with the server's `error_code` and
message, such as `TABLE_DOES_NOT_EXIST: Table 'main.sales.x' does not exist.` The exception's
`code` is:

- `NotFound` for a missing catalog, schema, or table
- `AccessDenied` for 401 and 403
- `Unsupported` for a view, or a table in another format (CSV, JSON, ...), and for a write to a
  table that Uni doesn't write
- `NoCredentials` for a write when the server vends no credentials, and for a read when it vends none
  on a refresh, or vends an S3-compatible endpoint without keys
- `InvalidConfig` for rows that don't match a Delta or Parquet table's columns, a `withPartitionBy`
  that differs from the table's partition columns, dropping a managed table without `purge`, and a
  token over plain HTTP to another host

A Delta write that the [Delta writer](./delta#writing-a-table) refuses, such as one to a table with
features Uni doesn't write, throws `ParquetException` before any file is written.

## Limitations

- **Delta features.** The Delta reader applies deletion vectors and column mapping, and reads v2
  checkpoints. It rejects a table with a feature it doesn't know, and the error names the feature. To read such a table, turn on UniForm Iceberg,
  which Uni then reads through the Iceberg endpoint. See [Delta Lake tables](./delta#what-is-not-supported).
- **Writes.** Managed Delta and UniForm tables aren't written, nor are external Delta tables whose
  protocol needs features Uni doesn't support (see [Delta Lake tables](./delta#writing-a-table)).
  Managed tables are created only as Iceberg tables through the Iceberg endpoint, never through staging
  tables. Catalogs aren't created. Volumes, functions, models, and Delta Sharing shares aren't
  read or written.
- **Iceberg on Azure.** Uni writes Iceberg tables only in S3 and GCS, so Databricks on Azure
  can't create or write managed Iceberg tables from Uni. External Delta and Parquet tables on
  Azure can be written.
- **Azure.** A Delta log may list files by absolute `abfss://` path, as shallow clones do. Uni reads
  the ones in the table's own container and storage account, and refuses a table with others.
