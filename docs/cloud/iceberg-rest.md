---
description: List, read, and write Apache Iceberg tables through an Iceberg REST catalog (AWS Glue, S3 Tables, Polaris, Snowflake Open Catalog, Unity Catalog, Lakekeeper, Nessie, R2) in pure Scala, with vended credentials and no iceberg-java.
---

# Iceberg REST catalogs

Hosted lakehouses expose their Iceberg tables through the
[Iceberg REST catalog](https://iceberg.apache.org/rest-catalog-spec/) protocol: AWS Glue, Amazon
S3 Tables, Apache Polaris and Snowflake Open Catalog, Databricks Unity Catalog, Lakekeeper,
Nessie, and Cloudflare R2 Data Catalog among them. `IcebergRestCatalog` in
`wvlet.uni.cloud.iceberg` lists their namespaces and tables, loads a table, and opens it with
Uni's [Iceberg reader](./iceberg), so filters, time travel, and deletes work as for a path. It
also creates namespaces and tables and commits to them with Uni's Iceberg writer: appends,
overwrites, row deletes and updates, schema changes, compaction, and snapshot expiry.

Uni commits to the same tables as Spark, Trino, Flink, and pyiceberg, so these engines can share a
catalog and write to the same tables.

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| List namespaces and tables, load and read tables | Yes | Yes | Yes | No |
| Create, write to, and drop tables and namespaces | Yes | Yes | Yes | No |

## Reading a table

```scala
import wvlet.uni.cloud.iceberg.{IcebergNamespace, IcebergRestCatalog, IcebergRestConfig, IcebergTableId}
import wvlet.uni.cloud.parquet.{ParquetDatasetOptions, ParquetFilter, ParquetReadOptions}
import wvlet.uni.log.LogSupport

object CatalogExample extends LogSupport:
  def run(): Unit =
    val catalog = IcebergRestCatalog(
      IcebergRestConfig()
        .withUri("https://catalog.example.com/api/catalog")
        .withWarehouse("analytics")
        .withBearerToken(sys.env("CATALOG_TOKEN"))
        .withVendedCredentials
    )
    try
      info(catalog.listNamespaces())                       // Seq(sales, web, ...)
      info(catalog.listTables(IcebergNamespace.of("web"))) // Seq(web.visits, ...)

      val ds = catalog.dataset(IcebergTableId.of("web", "visits"))
      try
        val jp = ds.readRows(ParquetReadOptions.default.withFilter(ParquetFilter.col("country") === "JP"))
        info(s"${jp.size} visits from JP")
      finally ds.close()
    finally catalog.close()
```

- `listNamespaces()` lists the top level; `listNamespaces(IcebergNamespace.of("a"))` lists the
  namespaces nested in `a`. Listings read every page the catalog returns.
- `loadTable(id)` returns the table's `metadataLocation`, `metadata`, and the `config` the
  catalog sent. `tableExists(id)` asks without loading the table.
- `dataset(id)` and `dataset(id, ParquetDatasetOptions.default.withSnapshotId(n))` open the
  current or an older snapshot. `dataset(store, id)` reads through an
  [object store](./storage) you configured yourself.
- A failed call throws `CloudException` with the HTTP status and the catalog's error type and
  message, such as `NoSuchTableException: Table does not exist`. Its `code` is
  `CloudErrorCode.NotFound` for a missing table or namespace and `AccessDenied` for 401 and 403.

## Writing to a table

The client writes with Uni's [Iceberg writer](./iceberg): data and manifest files go under the
table's location, written with the vended credentials, and each change is committed through the
catalog. The catalog checks that the table is still where the change started, so two writers never
overwrite each other's commits.

```scala
import wvlet.uni.cloud.iceberg.{IcebergNamespace, IcebergRestCatalog, IcebergRestConfig, IcebergTableId}
import wvlet.uni.cloud.parquet.{ParquetDatasetWriteOptions, ParquetFilter, ParquetWriteMode}
import wvlet.uni.log.LogSupport
import wvlet.uni.weaver.Weaver

case class Visit(id: Long, page: String, country: String) derives Weaver

object CatalogWriteExample extends LogSupport:
  def run(catalog: IcebergRestCatalog): Unit =
    val visits = IcebergTableId.of("web", "visits")
    val append = ParquetDatasetWriteOptions.default.withMode(ParquetWriteMode.Append)

    // The first write creates the table, partitioned by country, with its rows in one commit
    catalog.writeDataset(
      visits,
      Seq(Visit(1, "/", "JP"), Visit(2, "/docs", "US")),
      append.withPartitionBy("country")
    )
    catalog.writeDataset(visits, Seq(Visit(3, "/blog", "JP")), append)

    val deleted = catalog.deleteRows(visits, ParquetFilter.col("page") === "/blog")
    info(s"Deleted ${deleted} rows")
```

- `writeDataset(id, rows, options)` and `newDatasetWriter[A](id, options)` write case classes;
  `newDatasetRecordWriter` and `newDatasetBatchWriter` write records and column batches with a
  schema you give. `options` takes the same settings as a [dataset write](./parquet): the mode
  (`Append`, `Overwrite`), `withReplacedFiles`, partitioning, and file sizes.
- `newFileCommit(id, schema, options)` commits
  [files that other processes wrote](./iceberg#committing-files-written-elsewhere). Those processes
  need storage credentials of their own.
  With an [ID](./iceberg#going-on-after-a-crash), another process can finish the commit, and
  `findCommit(id, commitId)` tells whether it landed.
- Writing to a table that doesn't exist yet creates it from the rows' schema
  (create table as select). The table is staged, so no reader sees it before the rows are
  committed with it. When another writer creates the same table first, the write fails and its
  files are deleted.
- `deleteRows`, `updateRows`, `alterTable`, `compactTable`, and `expireSnapshots` take a table ID
  and work as their [`Iceberg.*` counterparts](./iceberg) do on a path: deletes and updates are
  merge-on-read, and an update keeps row IDs in a format version 3 table.
- `expireSnapshots` deletes the data and manifest files that only expired snapshots used. The
  catalog's own metadata files are left for the catalog to clean up.

### Concurrent writers

When another writer commits first, the catalog answers HTTP 409 and Uni retries on the new
snapshot, as it does for a table at a path. An append is moved onto the new snapshot. A delete or
update finds its rows again, because the other commit may have changed them. Uni stops after four
attempts. A write with
[`withExpectedSnapshot`](./iceberg#writing-rows-made-from-the-table) fails instead when the table
has another snapshot by then.

When the catalog can't tell whether a commit landed (HTTP 500, 502, or 504, or a connection that
breaks after sending), Uni loads the table again. If the new snapshot is there, the write
succeeded. Otherwise the write throws, and the written files are kept, since the commit may still
land. Commit requests are never retried automatically, so a retry can't be mistaken for another
writer's commit.

## Managing namespaces and tables

```scala
import wvlet.uni.cloud.parquet.{ParquetDatasetWriteOptions, ParquetSchema}
import wvlet.uni.surface.Surface

def manage(catalog: IcebergRestCatalog): Unit =
  val web = IcebergNamespace.of("web")
  catalog.createNamespace(web, Map("owner" -> "analytics"))

  val schema = ParquetSchema.fromSurface(Surface.of[Visit])
  catalog.createTable(
    IcebergTableId.of("web", "pages"),
    schema,
    ParquetDatasetWriteOptions.default.withPartitionBy("country")
  )

  catalog.renameTable(IcebergTableId.of("web", "pages"), IcebergTableId.of("web", "page_views"))
  catalog.dropTable(IcebergTableId.of("web", "page_views"))
  catalog.dropNamespace(web)
```

- `createTable(id, schema, options, location)` creates an empty table. `options` gives the
  partitioning (`withPartitionBy`, `withPartitionTransform`) and table properties (`withTableProperties`;
  `format-version` picks version 2 or 3). The catalog picks the location unless you pass one.
- `dropTable(id)` removes the table from the catalog and leaves its files. `dropTable(id,
  purge = true)` asks the catalog to delete the files too.
- `renameTable(from, to)` renames or moves a table between namespaces. The files stay where they
  are.
- `registerTable(id, metadataLocation)` adds an existing table to the catalog by its metadata file.
- `dropNamespace(ns)` drops an empty namespace.

## Authentication

| Method | Use it for |
|---|---|
| `withBearerToken(token)` | A personal access token (Unity Catalog, Lakekeeper, R2) |
| `withOAuth2(clientId, secret)` | OAuth2 client credentials (Polaris, Snowflake Open Catalog, Unity Catalog service principals) |
| `withSigV4(region, service)` | AWS Signature Version 4 (Glue: `glue`, S3 Tables: `s3tables`) |

- OAuth2 tokens come from `{uri}/v1/oauth/tokens`, or from the endpoint that
  `withOAuth2ServerUri(uri)` names. `withOAuth2Scope(scope)` sets the scope (default `catalog`).
  The client fetches a new token a minute before the old one expires, and once more when the
  catalog answers 401.
- SigV4 takes credentials from the default AWS chain (environment, web identity, profiles with
  SSO or roles, containers, instance metadata), or from the provider you pass as the third argument.
- Tokens go only over HTTPS, or plain HTTP to a loopback address. They never appear in
  `toString`, logs, or error messages.

## Vended credentials

With `withVendedCredentials`, the client asks the catalog for short-lived storage credentials
(`X-Iceberg-Access-Delegation: vended-credentials`) when it loads or creates a table. `dataset(id)`
reads the table's files with them, and writes create files with them:

- S3 keys (`s3.access-key-id`, `s3.secret-access-key`, `s3.session-token`, with `s3.region`,
  `s3.endpoint`, and `s3.path-style-access`), GCS tokens (`gcs.oauth2.token`), and ADLS SAS tokens
  (`adls.sas-token.<account host>`, read from `abfss://` locations as Uni's `az://` store) are used. When the
  catalog sends a `storage-credentials` list, the entry with the longest prefix of the table's
  metadata location wins.
- Five minutes before the credentials expire, the client fetches new ones: from the catalog's
  credentials endpoint when it lists one, else by loading the table again.
- When the catalog vends nothing (or you leave the option off), the table is read and written with
  the default store for its scheme, which uses your own cloud credentials. The catalog's
  `s3.endpoint` is then ignored, so your credentials go only to AWS or to an `s3.endpoint` you set
  yourself with `withProperty("s3.endpoint", ...)`. An `abfss://` table has no default store, so
  without a vended SAS token it can't be read.
- `withVendedWritesOnly` refuses a write, with `NoCredentials`, when the catalog vends no
  credentials for the table, instead of writing with your own. Reads are unchanged. The catalogs
  that the [Unity Catalog client](./unity-catalog) creates turn it on.
- `catalog.objectStore(table)` returns the store made from the catalog's storage settings, for
  reading other files of the table yourself, or `None` when the catalog sent none and for Azure
  tables. Close it when you are done.

## Catalog examples

### AWS Glue

Glue's endpoint takes the AWS account ID as the warehouse. With Lake Formation, Glue vends
credentials for the tables you may read:

```scala
import wvlet.uni.cloud.AwsCredentialsProvider

val glue = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://glue.us-east-1.amazonaws.com/iceberg")
    .withWarehouse("123456789012")
    .withSigV4("us-east-1", "glue")
    .withVendedCredentials
)
```

To read a catalog that another AWS account shares through a role, assume the role with the
external ID its trust policy requires:

```scala
val sharedRole = AwsCredentialsProvider.assumeRole(
  source = AwsCredentialsProvider.default,
  roleArn = "arn:aws:iam::210987654321:role/catalog-reader",
  externalId = Some("external-id-from-the-provider")
)
val sharedGlue = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://glue.us-east-1.amazonaws.com/iceberg")
    .withWarehouse("210987654321")
    .withSigV4("us-east-1", "glue", sharedRole)
    .withVendedCredentials
)
```

A `~/.aws/config` profile with `role_arn`, `source_profile`, and `external_id` works too: pass
`AwsCredentialsProvider.profile("catalog-reader")`.

### Amazon S3 Tables

The warehouse is the table bucket ARN, and the signing service is `s3tables`:

```scala
val s3Tables = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://s3tables.us-east-1.amazonaws.com/iceberg")
    .withWarehouse("arn:aws:s3tables:us-east-1:123456789012:bucket/analytics")
    .withSigV4("us-east-1", "s3tables")
)
```

### Apache Polaris and Snowflake Open Catalog

The warehouse is the catalog name. A service connection signs in with its client ID and secret:

```scala
val polaris = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://myorg-myaccount.snowflakecomputing.com/polaris/api/catalog")
    .withWarehouse("analytics")
    .withOAuth2(sys.env("POLARIS_CLIENT_ID"), sys.env("POLARIS_CLIENT_SECRET"))
    .withOAuth2Scope("PRINCIPAL_ROLE:ALL")
    .withVendedCredentials
)
```

### Unity Catalog

To list every Unity Catalog table, read Delta and Parquet tables as well, and write managed
Iceberg tables by their Unity Catalog names, use the [Unity Catalog client](./unity-catalog). It
goes through this endpoint for Iceberg tables.

Unity Catalog serves Iceberg reads of its tables (including Delta tables with UniForm), and
writes of managed Iceberg tables, under
`/api/2.1/unity-catalog/iceberg-rest`. The warehouse is the Unity Catalog name. Use a personal
access token, or a service principal's OAuth credentials with the workspace token endpoint:

```scala
val unity = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://my-workspace.cloud.databricks.com/api/2.1/unity-catalog/iceberg-rest")
    .withWarehouse("main")
    .withBearerToken(sys.env("DATABRICKS_TOKEN"))
    .withVendedCredentials
)

val unityM2M = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://my-workspace.cloud.databricks.com/api/2.1/unity-catalog/iceberg-rest")
    .withWarehouse("main")
    .withOAuth2(sys.env("DATABRICKS_CLIENT_ID"), sys.env("DATABRICKS_CLIENT_SECRET"))
    .withOAuth2ServerUri("https://my-workspace.cloud.databricks.com/oidc/v1/token")
    .withOAuth2Scope("all-apis")
    .withVendedCredentials
)
```

### Other catalogs

Lakekeeper, Nessie, Cloudflare R2 Data Catalog, and other servers that follow the spec need only
their URI, warehouse, and token. For R2, the catalog's URI and warehouse name are on the bucket's
settings page, and an R2 API token with catalog and storage access is the bearer token.

## Settings

- The catalog's `/v1/config` answer is read once. Its `defaults` are overridden by your
  `withProperty(key, value)` settings, and those by its `overrides`. Its `prefix`, `uri`, and
  `namespace-separator` shape every later request. `catalog.properties` shows the result.
- `withHeader(name, value)` adds a header to every catalog request. `withPageSize(n)` asks for
  smaller listing pages.
- `withHttpClient(config)` sets timeouts, retries, and proxies for catalog requests and for the
  stores made from vended credentials.

## Limits

- The calls are blocking, so they don't run in browsers.
- Each commit changes one table. The catalog's multi-table transactions
  (`/v1/{prefix}/transactions/commit`) are not used yet.
- Uni writes a table's files under `{location}/data` and `{location}/metadata`. A table whose
  `write.data.path` or `write.metadata.path` property points elsewhere is refused before anything
  is written.
- Uni writes catalog tables in object stores (`s3://`, `gs://`), not at local `file:` locations.
- A write that creates its table (create table as select) can't fetch new vended credentials,
  since the staged table isn't in the catalog yet. Keep it shorter than the credentials last, or
  create the table first with `createTable` and append to it.
- Tables at Azure `abfss://` locations are read with vended SAS tokens, but not written.
- One store serves a table. When a catalog vends different credentials for its data than for its
  metadata location, read the data with a store you configure.
