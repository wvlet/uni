# Iceberg REST catalog

This page owns the contract of `IcebergRestCatalog` (`uni/src/main/scala/wvlet/uni/cloud/iceberg/IcebergRest*.scala`). The user-facing page is [`docs/cloud/iceberg-rest.md`](../docs/cloud/iceberg-rest.md); reading the table itself follows [Data formats](data-formats.md).

## Requests

- `/v1/config` is read once per catalog, on first use. Properties merge as server `defaults`, then `IcebergRestConfig.properties`, then server `overrides`. The merged `uri`, `prefix`, and `namespace-separator` shape every later path; `prefix` goes in verbatim (servers send it already encoded, such as an S3 Tables ARN).
- Namespaces join their levels with `namespace-separator` (URL-decoded from the config), default `\u001F`, and the joined string is encoded as one path segment. The `parent` query parameter uses the same join.
- Listings follow `next-page-token` until it is absent. A repeated token fails instead of looping.
- Only shared code and `HttpClientConfig` (no `java.net`): tests swap the transport with `withChannelFactory`, and the stores made from vended credentials use the same `HttpClientConfig`.

## Auth

- One auth mode per catalog (`IcebergRestAuth`). Bearer and OAuth2 refuse a plain-HTTP catalog or token endpoint unless the host is loopback (`AuthHttp.isSecure`, shared with `wvlet.uni.auth`).
- The OAuth2 client-credentials token call has `AuthHttp`'s limits: no redirects, no retries, 1 MiB bodies. A token is fetched again 60 s before `expires_in` runs out, and once after a 401; a second 401 is the caller's error. The client secret lives here, not in `wvlet.uni.auth`, whose login is public-client only ([Authentication](auth.md#client-login)).
- SigV4 signs every catalog request. Services other than `s3` sign the path encoded a second time, as the AWS SDKs do; changing that breaks Glue and S3 Tables for namespaces with encoded characters.

## Vended credentials

- `X-Iceberg-Access-Delegation: vended-credentials` goes only on load-table and credentials calls, and only when `withVendedCredentials` is on.
- A table's storage settings are the catalog properties, then the load-table `config`, then the `storage-credentials` entry with the longest prefix of the metadata location. One store serves the table.
- Providers fetch new credentials 5 minutes before the `...expires-at...` time, through the `.../credentials` endpoint when `/v1/config` lists it in `endpoints`, else by loading the table again. A refresh that returns no credentials throws `NoCredentials`; it never falls back to ambient credentials.
- Azure SAS vending is not mapped: Iceberg's `abfss://container@account...` locations need a translation to Uni's `az://` store first.

## No secrets in output

- `toString` of `IcebergRestConfig`, `IcebergRestAuth`, `IcebergRestCatalog`, `IcebergLoadedTable`, and `IcebergStorageCredential` shows no token, secret, header, property value, or vended config.
- Errors carry the server's `ErrorModel` type (checked against a plain identifier pattern) and its message cut to one line of 300 characters. OAuth2 failures carry only a plain `error` code, never `error_description`, which may echo the request.

## Tests

- `IcebergRestCatalogTest` runs a fake catalog and a path-style S3 endpoint behind one `HttpChannelFactory` on every platform, including an end-to-end read of the `v2_deletes` fixture from an `s3://` location signed with vended keys.
