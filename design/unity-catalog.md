# Unity Catalog

This page owns the contract of `UnityCatalog` (`uni/src/main/scala/wvlet/uni/cloud/unity/`). The user-facing page is [`docs/cloud/unity-catalog.md`](../docs/cloud/unity-catalog.md). Iceberg reads go through the [Iceberg REST catalog](iceberg-rest.md), and the table files follow [Data formats](data-formats.md).

## Requests

- The API is `{uri}/api/2.1/unity-catalog`; `withUri` drops that suffix when given, so a pasted API URL works. Databricks and open-source Unity Catalog serve the same paths for catalogs, schemas, tables, and temporary table credentials.
- Listings send `max_results` only with `withPageSize` and follow `next_page_token` until it is absent. A repeated token fails instead of looping.
- `tableExists` uses Databricks' `/tables/{name}/exists`; open-source Unity Catalog has none, so a 404, 405, or 501 there falls back to get table. The full name goes in as one encoded path segment.
- Blocking, on `HttpClientConfig` only (JVM, Native, Node.js). Tests swap the transport with `withChannelFactory`.

## Format routing

- `ICEBERG` (Databricks managed Iceberg), and `DELTA` whose `delta.universalFormat.enabledFormats` contains `iceberg`: `icebergCatalog(catalog)`, an `IcebergRestCatalog` at `{api}/{icebergPath}` with the catalog name as warehouse and vended credentials on. UniForm requires column mapping, which Uni's Delta writer refuses, so these tables always take the Iceberg path, for reads and writes alike. `icebergPath` defaults to `iceberg-rest` (Databricks); open-source serves `iceberg`.
- Other `DELTA`: `ParquetTableFormat.Delta` on `storage_location`. Deletion vectors and column mapping are applied, and v2 checkpoints are read. Unknown reader features fail by name; the docs point to UniForm.
- `PARQUET`: `ParquetTableFormat.Files`, so a stray `_delta_log/` or `metadata/` folder doesn't change the read.
- Anything else, including views (no format), throws `CloudErrorCode.Unsupported`. Open-source Unity Catalog's format enum has no `ICEBERG`.
- `file:` locations (open-source local tables) are read from the local file system without asking for credentials.

## Writes

What Uni writes:

- ICEBERG tables, through `icebergCatalog` and the shared Iceberg writer ([Iceberg REST](iceberg-rest.md#writes)). A missing name written with `ParquetTableFormat.Iceberg` is created by the staged create-as-select, which Databricks makes a managed Iceberg table. `POST /tables` can't create managed Iceberg tables.
- External PARQUET tables, as `ParquetTableFormat.Files` under `storage_location`. `UnityColumnTypes.checkColumns` compares the written schema with the UC columns (names case-insensitive, order, `type_name`; DECIMAL and nested types by `type_text`; CHAR/VARCHAR take STRING) before any credential call. The UC partition columns (`partition_index`) become the write's `partitionBy`; a different `withPartitionBy` fails. An overwrite isn't atomic, and the docs say so.
- External DELTA tables (not UniForm), through the Delta writer ([Data formats](data-formats.md#delta-writes)) on `storage_location` with the same column check, partition rule, and `READ_WRITE` store as PARQUET. The first write to an empty location creates version 0 from the rows' schema and the UC partition columns, so `createTable(..., "DELTA")` needs no log; OSS UC 0.8 accepts one on an empty or missing location (checked live, see [Testing](testing.md#unity-catalog-live-check)), and Databricks is unchecked. The protocol allowlist refuses `catalogManaged` even when UC says EXTERNAL. UC's columns aren't updated: the writer never changes the schema.
- Not written, refused with `Unsupported` before any credential call or file:
  - Managed DELTA, whatever the server: Databricks lets external engines write it only through catalog-managed commits, and OSS UC managed tables use them too. Writing `_delta_log` directly would bypass the catalog's commit coordinator. Revisit once catalog-managed commits leave preview.
  - UniForm: Databricks serves Iceberg REST for it read-only.
  - Views and other formats.
- Writes and the routing decision are on `UnityCatalog.writeTarget`; a missing table with no Iceberg format is `NotFound`, never a guessed location.
- `createTable` sends EXTERNAL only, with `type_json` as the Spark field JSON that Databricks expects. Staging tables, managed OSS tables, and catalogs are out.
- `dropTable` reads the table first and refuses a MANAGED one without `purge = true`, since `DELETE /tables` deletes its data. `dropSchema` passes `force`.
- Writes use vended credentials only (always-gate: credentials). `READ_WRITE` that vends nothing for the location's scheme throws `NoCredentials` before `VendedStorage.open`, which would otherwise build an S3 store from `withS3Region` alone and sign with the user's keys. The Iceberg catalogs that `icebergCatalog` creates set `IcebergRestConfig.vendedWritesOnly` for the same reason. Tests assert that no storage request is sent.

## Credentials

- One temporary-credentials call (`operation: READ`, or `READ_WRITE` for a write) per opened table. `aws_temp_credentials`, `gcp_oauth_token`, and `azure_user_delegation_sas` map to S3, GCS, and Azure stores through `VendedStorage`, shared with the Iceberg client; `expiration_time` is epoch milliseconds. R2 credentials are not mapped.
- The dataset owns its store (`Parquet.datasetOwningStore`). Providers refresh 5 minutes before expiry by calling the endpoint again; a refresh with no credentials throws `NoCredentials` and never falls back to ambient credentials. When the first call vends nothing, a read uses the default store for the scheme, as in the Iceberg client; a write fails (see Writes).
- Vended AWS keys carry no region: `withS3Region`, else the `S3Config` chain with `withDetectRegion(true)`. `S3ObjectStore` then builds and signs a new request for the region in `x-amz-bucket-region`; it never follows the redirect's `Location`. The header becomes part of a host name, so only a well-formed region name counts, and only without a custom endpoint.
- OSS UC vends S3-compatible storage with `external_location_settings.s3_compatible` (`endpoint`, `region`, `path_style_access`); its spec forbids using the keys without it. The store goes to that endpoint. Settings without a readable `s3_compatible` refuse the credentials with `Unsupported`. An `endpoint-only` vend (no keys) is `NoCredentials` for reads too, not the default-store fallback above, since ambient keys would be signed for an endpoint the catalog chose.
- Such stores have a custom endpoint, so a Delta commit needs `UnityCatalogConfig.withS3ConditionalWrites(true)` (the user's statement that the storage honors `If-None-Match`); without it the write fails with `Unsupported`, naming that option, before any file is written. versitygw honors it.
- Azure `abfss://container@account.dfs.<suffix>/p` reads as `az://container/p` at `https://account.blob.<suffix>`. Absolute `abfss://` paths inside a Delta log are rewritten the same way when the container and the account are the table's; `az://` names no account, so `ParquetDataset.azurePath` compares it with the store's, and other paths are refused. No live Azure check exists; tests use a fake Blob endpoint.

## Auth

- `Anonymous`, `Bearer`, or `OAuthM2M`. Bearer and OAuth M2M refuse plain HTTP unless the host is loopback (`AuthHttp.isSecure`).
- OAuth M2M uses `OAuth2ClientCredentials` (shared with the Iceberg client) with HTTP Basic client auth, scope `all-apis`, at `{uri}/oidc/v1/token`: refreshed 60 s before `expires_in`, and once after a 401. The Iceberg catalogs that `icebergCatalog` creates share this token instance instead of fetching their own.

## Errors and secrets

- `CloudException` carries the HTTP status, the server's `error_code` (checked against a plain identifier pattern), and `message` cut to one line of 300 characters. 404 or a `NOT_FOUND` / `*_DOES_NOT_EXIST` code → `NotFound`; 401/403 or `PERMISSION_DENIED` / `UNAUTHENTICATED` → `AccessDenied`; else `InvalidResponse`.
- `toString` of the config, auth, client, table info, and vended credentials shows no token, secret, SAS signature, or key.

## Tests

- `UnityCatalogTest` runs `FakeUnityCatalog` on every platform: the catalog API, its token endpoint, a `FakeRestCatalog` under `iceberg-rest`, and S3 (virtual-hosted) and Azure Blob endpoints that serve `parquet/delta` fixtures plus hand-written objects. It reads the `partitioned` Delta fixture from `s3://` and `abfss://` with vended credentials.
- `UnityCatalogLiveTest` runs against a real server only when asked ([Testing](testing.md#unity-catalog-live-check)).
- `UnityCatalogWriteTest` adds schema and table create/delete, `READ_WRITE` vending (`denyWrites`), S3 PUT/DELETE under `written/` (a PUT with `If-None-Match: *` on an existing key gets 412, for Delta commits), the Iceberg fake's `https://s3.test/` store, and an S3-compatible path-style endpoint (`s3CompatibleKeys`, shaped like an OSS UC 0.8 response), on every platform.
