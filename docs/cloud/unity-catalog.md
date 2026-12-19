---
description: List and read Delta, Iceberg, and Parquet tables governed by Unity Catalog (Databricks or open source) in pure Scala on the JVM, Scala Native, and Node.js, with temporary credentials and no Spark or Databricks SDK.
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

The client only reads. To write Iceberg tables that Unity Catalog governs, use its Iceberg REST
endpoint with [`IcebergRestCatalog`](./iceberg-rest#unity-catalog).

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| List catalogs, schemas, and tables, and read tables | Yes | Yes | Yes | No |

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

Tables at `file:` locations are read from the local file system.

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
- The vended AWS keys don't include a region. Set it with `withS3Region(region)`. Otherwise
  `AWS_REGION` or your AWS profile is used, and a read in the wrong region fails with an error
  that names the bucket's region.
- When the server vends nothing at all, the table is read with the default store for its scheme,
  which uses your own cloud credentials.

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

## Errors

A failed call throws `CloudException` with the HTTP status, and with the server's `error_code` and
message, such as `TABLE_DOES_NOT_EXIST: Table 'main.sales.x' does not exist.` The exception's
`code` is:

- `NotFound` for a missing catalog, schema, or table
- `AccessDenied` for 401 and 403
- `Unsupported` for a view, or a table in another format (CSV, JSON, ...)

## Limitations

- **Delta features.** The Delta reader rejects deletion vectors, column mapping, and v2
  checkpoints, and the error names the feature. Databricks enables deletion vectors by default for
  new tables. To read such a table, turn on UniForm Iceberg, which Uni then reads through the
  Iceberg endpoint. See [Delta Lake tables](./delta#what-is-not-supported).
- **Reads only.** The client doesn't create tables or commit to them, and it doesn't read
  volumes, functions, models, or Delta Sharing shares.
- **Azure.** Absolute `abfss://` file paths inside a Delta log aren't mapped to `az://`. Tables
  whose log lists files by relative path (the usual case) read normally.
