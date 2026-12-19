---
description: List and read Apache Iceberg tables through an Iceberg REST catalog (AWS Glue, S3 Tables, Polaris, Snowflake Open Catalog, Unity Catalog, Lakekeeper, Nessie, R2) in pure Scala, with vended credentials and no iceberg-java.
---

# Iceberg REST catalogs

Hosted lakehouses expose their Iceberg tables through the
[Iceberg REST catalog](https://iceberg.apache.org/rest-catalog-spec/) protocol: AWS Glue, Amazon
S3 Tables, Apache Polaris and Snowflake Open Catalog, Databricks Unity Catalog, Lakekeeper,
Nessie, and Cloudflare R2 Data Catalog among them. `IcebergRestCatalog` in
`wvlet.uni.cloud.iceberg` lists their namespaces and tables, loads a table, and opens it with
Uni's [Iceberg reader](./iceberg), so filters, time travel, and deletes work as for a path.

The client reads tables. To create tables or commit to them, use the catalog's own engine, or
Spark, Trino, Flink, or pyiceberg, which work well alongside Uni.

| | JVM | Scala Native | Node.js | Browsers |
|---|---|---|---|---|
| List namespaces and tables, load and read tables | Yes | Yes | Yes | No |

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
        .withVendedCredentials()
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
- SigV4 takes credentials from the default AWS chain (environment, profiles with SSO or roles,
  containers, instance metadata), or from the provider you pass as the third argument.
- Tokens go only over HTTPS, or plain HTTP to a loopback address. They never appear in
  `toString`, logs, or error messages.

## Vended credentials

With `withVendedCredentials()`, the client asks the catalog for short-lived storage credentials
(`X-Iceberg-Access-Delegation: vended-credentials`), and `dataset(id)` reads the table's files with
them:

- S3 keys (`s3.access-key-id`, `s3.secret-access-key`, `s3.session-token`, with `s3.region`,
  `s3.endpoint`, and `s3.path-style-access`) and GCS tokens (`gcs.oauth2.token`) are used. When the
  catalog sends a `storage-credentials` list, the entry with the longest prefix of the table's
  metadata location wins.
- Five minutes before the credentials expire, the client fetches new ones: from the catalog's
  credentials endpoint when it lists one, else by loading the table again.
- When the catalog vends nothing (or you leave the option off), the table is read with the default
  store for its scheme, which uses your own cloud credentials.
- `catalog.objectStore(table)` returns the store made from vended credentials, for reading other
  files of the table yourself. Close it when you are done.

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
    .withVendedCredentials()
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
    .withVendedCredentials()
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
    .withVendedCredentials()
)
```

### Unity Catalog

Unity Catalog serves Iceberg reads of its tables (including Delta tables with UniForm) under
`/api/2.1/unity-catalog/iceberg-rest`. The warehouse is the Unity Catalog name. Use a personal
access token, or a service principal's OAuth credentials with the workspace token endpoint:

```scala
val unity = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://my-workspace.cloud.databricks.com/api/2.1/unity-catalog/iceberg-rest")
    .withWarehouse("main")
    .withBearerToken(sys.env("DATABRICKS_TOKEN"))
    .withVendedCredentials()
)

val unityM2M = IcebergRestCatalog(
  IcebergRestConfig()
    .withUri("https://my-workspace.cloud.databricks.com/api/2.1/unity-catalog/iceberg-rest")
    .withWarehouse("main")
    .withOAuth2(sys.env("DATABRICKS_CLIENT_ID"), sys.env("DATABRICKS_CLIENT_SECRET"))
    .withOAuth2ServerUri("https://my-workspace.cloud.databricks.com/oidc/v1/token")
    .withOAuth2Scope("all-apis")
    .withVendedCredentials()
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

- Reads only: creating, committing to, renaming, or dropping tables through the catalog is not
  supported yet.
- The calls are blocking, so they don't run in browsers.
- Vended Azure SAS tokens are not used yet, since Iceberg's `abfss://` locations need mapping to
  Uni's `az://` store. Read such tables with `dataset(store, id)` and an `AzureConfig` of your own.
- One store serves a table. When a catalog vends different credentials for its data than for its
  metadata location, read the data with a store you configure.
