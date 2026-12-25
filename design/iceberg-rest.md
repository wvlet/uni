# Iceberg REST catalog

This page owns the contract of `IcebergRestCatalog` (`uni/src/main/scala/wvlet/uni/cloud/iceberg/IcebergRest*.scala`). The user-facing page is [`docs/cloud/iceberg-rest.md`](../docs/cloud/iceberg-rest.md); reading the table itself follows [Data formats](data-formats.md).

## Requests

- `/v1/config` is read once per catalog, on first use. Properties merge as server `defaults`, then `IcebergRestConfig.properties`, then server `overrides`. The merged `uri`, `prefix`, and `namespace-separator` shape every later path; `prefix` goes in verbatim (servers send it already encoded, such as an S3 Tables ARN).
- Namespaces join their levels with `namespace-separator` (URL-decoded from the config), default `\u001F`, and the joined string is encoded as one path segment. The `parent` query parameter uses the same join.
- Listings follow `next-page-token` until it is absent. A repeated token fails instead of looping.
- Only shared code and `HttpClientConfig` (no `java.net`): tests swap the transport with `withChannelFactory`, and the stores made from vended credentials use the same `HttpClientConfig`.

## Auth

- One auth mode per catalog (`IcebergRestAuth`). Bearer and OAuth2 refuse a plain-HTTP catalog or token endpoint unless the host is loopback (`AuthHttp.isSecure`, shared with `wvlet.uni.auth`).
- The OAuth2 client-credentials token call has `AuthHttp`'s limits: no redirects, no retries, and reading stops at 1 MiB whatever the status (`HttpSyncClient.sendCapped`; a plain `send` reads the whole body on the JVM and Scala Native). A token is fetched again 60 s before `expires_in` runs out, and once after a 401; a second 401 is the caller's error. The client secret lives in `wvlet.uni.cloud.OAuth2ClientCredentials`, shared with the [Unity Catalog client](unity-catalog.md), not in `wvlet.uni.auth`, whose login is public-client only ([Authentication](auth.md#client-login)).
- SigV4 signs every catalog request. Services other than `s3` sign the path encoded a second time, as the AWS SDKs do; changing that breaks Glue and S3 Tables for namespaces with encoded characters.

## Vended credentials

- `X-Iceberg-Access-Delegation: vended-credentials` goes only on load-table, create-table (staged or not), and credentials calls, and only when `withVendedCredentials` is on. A create carries it because a staged create's data is written under the location it returns.
- A table's storage settings are the catalog properties, then the load-table `config`, then the `storage-credentials` entry with the longest prefix of the metadata location. One store serves the table.
- Providers fetch new credentials 5 minutes before the `...expires-at...` time, through the `.../credentials` endpoint when `/v1/config` lists it in `endpoints`, else by loading the table again. A refresh that returns no credentials throws `NoCredentials`; it never falls back to ambient credentials.
- `vendedWritesOnly` (set by the Unity Catalog client) refuses a write when the table's settings carry no vended keys, checked with `IcebergRestStorage.hasCredentials` rather than the store: a store made from `s3.region` alone signs with the user's own keys. Reads are unchanged.
- The catalog's `s3.endpoint` is used only with keys it vends. Without them the store signs with the user's own credentials, so it takes `s3.endpoint` only from `IcebergRestConfig.properties`; a catalog-chosen host would otherwise receive signed requests and session tokens (`IcebergRestStorage.settingsOf`).
- The stores come from `wvlet.uni.cloud.storage.VendedStorage`, shared with the [Unity Catalog client](unity-catalog.md). An `abfss://container@account.dfs...` location reads as `az://container/...` on the account's Blob endpoint with the `adls.sas-token.<host>` (or `.<account>`) token; Iceberg metadata paths under the table location are relocated, as for a moved table. Writes to Azure locations are refused, since written metadata would need `abfss://` paths.

## Writes

- Every write runs Uni's Iceberg writer (`IcebergWrite`) on a `DatasetTarget.Objects` whose `catalog` is an `IcebergCatalogTable`. The writer's `load` and metadata commit become `Step.LoadCatalog` and `Step.CommitCatalog`; everything else (data files, manifests, manifest lists, rebase and replan rules, `MaxAttempts`) is shared with Hadoop tables. Only the sync interpreter runs catalog steps; the async one rejects them.
- The commit sends the difference between the loaded metadata and the writer's new metadata (`IcebergRestCommit.diff`), with the requirements iceberg-java derives: `assert-table-uuid` always; `assert-ref-snapshot-id` for each changed ref, and for `main` whenever snapshots are added or removed; `assert-current-schema-id` / `assert-last-assigned-field-id`, `assert-default-spec-id` / `assert-last-assigned-partition-id`, and `assert-default-sort-order-id` with those changes. A newly added schema, spec, or sort order is set current as `-1`, since a catalog may renumber it.
- Keys the catalog maintains (`last-updated-ms`, `snapshot-log`, `metadata-log`, `last-sequence-number`, `next-row-id`, `last-column-id`, `last-partition-id`, `current-snapshot-id`, statistics) are not diffed. Any other top-level change without an update fails before the POST.
- A write to a missing table stages the create and commits it with `assert-create` plus `assign-uuid`, `upgrade-format-version`, the schema, spec, and sort order, `set-location`, properties, and the first snapshot. A 409 on it means another client created the table: the write fails ("created the Iceberg table") and deletes its files.
- Catalog writes go through a `noRetry` client. A retried POST that had landed would fail its requirements, and the 409 would be read as another writer's commit.
- 409 is a lost race: reload, take the commit as landed when its snapshot is there, else rebase or plan again (a write with `expectedSnapshot` first fails when the current snapshot is another one). 500, 502, 504, and a transport failure are an unknown state (`CommitStateUnknown`): reload, and when the snapshot isn't there or the reload fails too, throw and keep every written file.
- A catalog target never lists its location (staged and uncommitted files of other writers may be there), writes no `version-hint.text`, and its expiry never deletes metadata files, which the catalog owns.
- Files go under `{location}/data` and `{location}/metadata`. A table whose `write.data.path` or `write.metadata.path` points elsewhere is refused before writing, as are non-object-store locations.
- Renames and drops are catalog calls; no file moves. `purge` is passed as `purgeRequested`.

## No secrets in output

- `toString` of `IcebergRestConfig`, `IcebergRestAuth`, `IcebergRestCatalog`, `IcebergLoadedTable`, and `IcebergStorageCredential` shows no token, secret, header, property value, or vended config.
- Errors carry the server's `ErrorModel` type (checked against a plain identifier pattern) and its message cut to one line of 300 characters. OAuth2 failures carry only a plain `error` code, never `error_description`, which may echo the request.

## Tests

- `IcebergRestCatalogTest` runs a fake catalog and a path-style S3 endpoint behind one `HttpChannelFactory` on every platform, including an end-to-end read of the `v2_deletes` fixture from an `s3://` location signed with vended keys.
- `IcebergRestWriteTest` writes through the same fake: it checks requirements and applies updates as a server does (`FakeTableMetadata`), keeps written objects in memory, runs another writer from a `beforeCommit` hook to force 409s, and answers commits with 502/504 (`commitFailures`, applied or not) for the unknown state.
