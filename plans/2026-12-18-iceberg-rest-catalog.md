# Iceberg REST catalog client (read path)

## Goals

- Let Scala apps on the JVM, Scala Native, and Node.js list and read Iceberg tables in hosted lakehouses (AWS Glue, S3 Tables, Polaris / Snowflake Open Catalog, Unity Catalog's Iceberg REST endpoint, Lakekeeper, Nessie, R2) without iceberg-java.
- Reuse what Uni already has: the HTTP client, SigV4 and the AWS credential chain, the object stores, and the Iceberg reader (deletes, pruning, time travel).

## Background

- The reader already opens a table from a `.metadata.json` path, including catalog-owned `NNNNN-uuid.metadata.json` names, through `Parquet.dataset(store, path)`. A catalog only has to resolve a table to its `metadata-location` and give the reader an `ObjectStore` that can read it.
- Hosted catalogs often don't grant direct storage access: they vend short-lived credentials in the load-table response (`config` keys or the newer `storage-credentials` list). Object stores already take credential *providers*, so vended credentials can refresh behind the store.
- `HttpClientConfig.withChannelFactory` lets tests run an in-process fake catalog on all three platforms with no sockets.
- `design/auth.md` limits `wvlet.uni.auth` login to public clients. The catalog's OAuth2 client-credentials flow is a machine credential for one API, so it lives in the catalog client, not in `wvlet.uni.auth`.

## Design

Lane: Standard (credentials and OAuth are an always-gate area). The launch prompt spells out the scope and authorizes merge when green, so this note is shared as an FYI and work proceeds.

User flow:

- A user builds `IcebergRestConfig` with the catalog URI, an optional warehouse, and one auth mode, then opens `IcebergRestCatalog(config)`.
- `listNamespaces()` / `listTables(ns)` browse; `loadTable(ns, name)` returns the metadata location, metadata JSON, and vended config.
- `catalog.dataset(ns, name)` (with optional `ParquetDatasetOptions`) returns a normal `ParquetDataset`; filters, snapshots, and deletes work as for a path.
- Failures throw `CloudException` with the HTTP status and the server's `ErrorModel` type and message, so "table not found" and "forbidden" read the same as other cloud errors.

Decisions:

- Sync API, like the other `Iceberg.*` operations (JVM, Native, Node.js), on a sync client from the config's `HttpClientConfig` (no `java.net`). Browser use needs CORS on the catalog and an async variant: a follow-up.
- `GET /v1/config?warehouse=...` runs once on first use; `overrides` win over client settings, which win over `defaults`. The `prefix` goes into every path, and a `namespace-separator` from the server replaces the `%1F` default.
- Paging follows `next-page-token` until it is absent; an optional page size is sent as `pageSize`.
- Auth modes are mutually exclusive: `withBearerToken`, `withOAuth2(clientId, secret)` (token endpoint `{uri}/v1/oauth/tokens` or `withOAuth2ServerUri`, optional scope, refreshed before `expires_in` runs out and once on a 401), and `withSigV4(region, service = "glue", provider = AwsCredentialsProvider.default)`.
- Assume-role with an external id gets a public `AwsCredentialsProvider.assumeRole(source, roleArn, externalId, ...)` (cached, refreshed before expiry), besides the existing `~/.aws/config` profile with `role_arn` + `external_id` + `source_profile`. Today only profiles can do it.
- Bearer and OAuth2 over plain HTTP are refused unless the host is loopback (the `isLoopbackHost` check `wvlet.uni.auth` uses). The token call follows `design/auth.md`'s token-endpoint limits: no redirects, no retries, 1 MiB bodies. Tokens and secrets never appear in `toString`, logs, or exception messages.
- `withVendedCredentials` sends `X-Iceberg-Access-Delegation: vended-credentials`. The storage credential for a table is the `storage-credentials` entry with the longest prefix of the metadata location, else the table `config`, else the catalog config.
- Vended S3 keys (`s3.access-key-id`, `s3.secret-access-key`, `s3.session-token`, `s3.region`, `s3.endpoint`, `s3.path-style-access`) and GCS `gcs.oauth2.token` become object-store configs. Their providers refresh shortly before the `...expires-at...` time: through the spec's `.../credentials` endpoint when the server advertises it, else by reloading the table.
- One store per table: credentials are chosen by the metadata location's longest prefix, and the catalog closes stores it creates. A table whose data sits under a prefix with other credentials is a follow-up (a routing store).
- The vended store uses the catalog's `HttpClientConfig`, so one channel factory serves both in tests.
- Without vended credentials, the caller passes an `ObjectStore` (or the default store for the scheme is used), so Glue with direct S3 access also works.
- A new `design/iceberg-rest.md` page (with a row in `design/README.md`) records the contract: precedence of config, credential choice, refresh, and the no-secrets rule.
- Tests use a fake catalog as a hand-written `HttpChannelFactory` in shared test code: config and prefix, paging, OAuth2 refresh, SigV4 headers, vended credentials, error mapping. End-to-end reads of the `v2_deletes` fixture go through `loadTable`, once from a local path and once from an `s3://` location that the same fake serves and that checks the vended key signed each request.
- Docs: `docs/cloud/iceberg-rest.md` with Glue, S3 Tables, Polaris, and Unity Catalog examples; a row in `for-ai-agents.md` and the `uni` skill (plugin version bump); the sync/async bullet in `design/data-formats.md`.
- Decided without asking: sync only now (browser async is a follow-up); S3 and GCS vending ship (each maps onto an existing credential type), refresh tested on S3. Azure SAS waits: `abfss://` locations need mapping to Uni's `az://` store first.

Follow-ups (not in this PR): async/browser API, Unity Catalog's native API (Delta + temporary credentials), REST commits, and Wvlet's `iceberg_rest` profile catalog.

## Alternatives and Why Not?

- **Wrap iceberg-java on the JVM.** Large dependency tree and JVM only; Uni already reads the table itself.
- **Put the OAuth2 client-credentials flow in `wvlet.uni.auth`.** That package is public-client login by contract; a client secret there would widen it.
- **Run the fake catalog on a real socket server.** Node.js and Native socket servers add flakiness; a channel factory covers the same HTTP contract on every platform.
