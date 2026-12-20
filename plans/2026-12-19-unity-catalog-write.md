# Unity Catalog writes

## Goals

- Let a Uni program create, write, and drop Unity Catalog tables on Databricks and open-source Unity Catalog (OSS UC), with UC's governance (privileges, vended credentials). Today Uni can only read them (PR #1345).
- Keep the read client's contract: one client, the same auth modes, and no secrets in output. Reads fall back to the default store when UC vends nothing (design/unity-catalog.md). Writes are stricter: vended credentials only.

## Background

- **Uni has no Delta writer.** `ParquetDatasetWriter` refuses `ParquetTableFormat.Delta` ("Uni doesn't write Delta Lake tables yet"). `DeltaLog` only reads. A Delta commit (`_delta_log/{n}.json` via `putIfAbsent`, add/remove actions, stats, protocol/metadata) is new work in the shared writer, not UC plumbing.
- **Iceberg writes exist.** `IcebergRestCatalog` writes, creates (CTAS), and drops tables. `UnityCatalog.icebergCatalog(catalog)` already returns one at UC's Iceberg endpoint with shared auth, so its write methods are callable today. They are not tested or documented against UC.
- **Databricks** lets external engines do the following:
  - Managed Iceberg: create and write through the Iceberg REST catalog.
  - External Delta: create and write through the UC REST API, with `READ_WRITE` table credentials.
  - Managed Delta: write only when the table has catalog-managed commits (`delta.feature.catalogManaged`). Commits then go through UC's commits API, not `putIfAbsent` on the log.
  - UniForm (Delta with Iceberg reads) and foreign Iceberg: read-only through Iceberg REST.
- **OSS UC**: `POST /tables` creates EXTERNAL tables. Managed tables need a staging flow (`/staging-tables`, then `PATH_CREATE_TABLE` path credentials, then promote) and catalog-managed commits. Its Iceberg endpoint (`iceberg`) serves reads only.
- Uni's Iceberg writes refuse Azure (`abfss://`) locations, so Databricks on Azure gets no Iceberg writes from this PR. The note keeps that limit and documents it: lifting it means writing `abfss://` metadata paths in the Iceberg writer, a separate change.

## Design

Lane: Standard. This PR adds new public write APIs, and its credentials and table deletion are always-gate areas.

User flow: a data engineer holding a PAT or service principal writes rows, reads them back with `dataset`, and later drops the table. Each failure names the table and the reason.

- Databricks: the engineer creates a schema, then writes a managed Iceberg table by CTAS (`writeDataset` on a missing name, with format Iceberg) or appends to an existing one.
- OSS UC (if question 1 splits): the engineer registers an external PARQUET table with a location they choose, then appends to it or overwrites it.
- Back out: `dropTable`. External tables keep their files. Managed tables lose their data, so they need `purge = true`.

- **What Uni supports**
  - Managed Iceberg on Databricks: create, write (append, overwrite, CTAS), and drop through `icebergCatalog`.
  - External PARQUET tables on both servers: register the table, then write plain files with `READ_WRITE` credentials.
  - External Delta: depends on question 1 below.
  - Not supported: writes to managed Delta (catalog-managed commits), to UniForm tables, and through OSS UC's Iceberg endpoint. Each one fails before any file is written, with `CloudErrorCode.Unsupported`, a message that names the table type, and the supported alternative.
  - These rules go into design/unity-catalog.md as the managed-table decision.
- **Catalog calls** on `UnityCatalog`:
  - `createSchema` / `dropSchema`.
  - `createTable` for EXTERNAL tables: `POST /tables` with columns from a `ParquetSchema`, a format, a storage location, and properties.
  - `dropTable(fullName, purge = false)`: `DELETE /tables/{full_name}` for any table type, including managed Iceberg.
    - External tables keep their files.
    - UC deletes a managed table's data, so a managed table is refused unless `purge = true`, the same flag `IcebergRestCatalog.dropTable` uses. Tests cover both cases.
  - Managed Iceberg tables are created through `icebergCatalog(...).createTable` or a CTAS write, because UC's `POST /tables` can't create them.
  - Catalog creation stays out, as do staging tables and OSS-managed tables.
- **Writes route by format**, like `dataset`: one `newDatasetWriter` / `newDatasetRecordWriter` / `newDatasetBatchWriter` / `writeDataset` family keyed by the UC full name.
  - ICEBERG goes to `icebergCatalog`.
  - PARQUET goes to `Files` on a store built from `READ_WRITE` credentials. The writer owns the store.
    - Before writing, Uni checks the written schema against the table's UC columns (names, order, type) and fails with the first mismatched column.
    - Supported modes: append and overwrite. Overwrite replaces files without atomicity, and the docs say so; Iceberg is the atomic choice.
  - DELTA follows question 1.
  - A missing table is an error unless the caller picks Iceberg CTAS. External tables need a caller-chosen location, so Uni doesn't guess one.
- **Credentials**
  - The existing temporary-credentials call takes the operation as a parameter: `READ` or `READ_WRITE`.
  - Refresh works as it does for reads, 5 minutes before expiry, and never falls back to ambient credentials.
  - A table that vends nothing for `READ_WRITE` fails, instead of writing with the default store. A write must not land with the user's own keys on a governed path. `file:` locations (OSS local) are still written directly.
  - Iceberg follows the same rule. Today `IcebergRestCatalog`'s write target falls back to `Parquet.storeFor(location)` when nothing is vended. The catalogs that `icebergCatalog` creates set a new `IcebergRestConfig` flag that refuses such writes (reads unchanged), and a test checks the refusal.
- **Errors**: the existing mapping. A 403 on `READ_WRITE` becomes `AccessDenied`, and its message names the privilege to check (`MODIFY`, plus `EXTERNAL USE SCHEMA` on Databricks).
- **Tests**: `FakeUnityCatalog` gains schema and table create/delete, `READ_WRITE` credentials with refresh, and the existing fake S3 and Iceberg write paths. Write, read-back, refusal, and drop cases run on JVM, JS (Node), and Native.
- **Docs**: a "Writing tables" section in docs/cloud/unity-catalog.md, updates to docs/guide/for-ai-agents.md and the uni plugin skill and references, and a plugin.json version bump.

### Question 1: external Delta writes

- **Recommended:** split. This PR leaves external Delta writes unsupported, with a clear error. A follow-up PR adds a general Delta writer (`ParquetTableFormat.Delta`, blind appends and overwrite, `putIfAbsent` commits with conflict retry) and then routes UC Delta writes to it.
  - Reason: the Delta writer serves every Uni user, not only UC users. It needs its own rules in design/data-formats.md (commit protocol, writer features, stats, conflict checks), and it doubles this PR's review surface.
- **Alternative:** build the Delta writer in this PR, covering append and overwrite on protocol (1, 2) tables without writer features.

## Alternatives and Why Not?

- **Write managed Delta tables directly to `_delta_log`.** Databricks forbids it, and it would bypass UC's commit coordinator and corrupt the table.
- **Implement catalog-managed commits.** Delta's catalog-managed protocol and UC's commits API are still preview. Revisit once they are stable and the Delta writer exists.
- **Fall back to ambient credentials for writes when none are vended.** That breaks the "vended only" rule and could write with broader keys than UC grants.
- **Create managed Iceberg tables through `POST /tables`.** UC rejects it; Iceberg REST is the documented path.
