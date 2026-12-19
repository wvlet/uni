# Iceberg REST catalog writes

## Goals

- Let Scala apps write to Iceberg tables in hosted lakehouses (Polaris, S3 Tables, Glue, Lakekeeper, Nessie, R2) through the REST catalog that PR #1343 reads from, without iceberg-java.
- Reuse Uni's Iceberg writer for everything it already does on Hadoop tables: append, overwrite, replaced files, schema changes, merge-on-read row deletes and updates, compaction, and snapshot expiry. Only the commit point changes.
- Manage catalog objects: create (including staged create for CTAS), drop, rename, and register tables; create and drop namespaces.

## Background

- The writer plans every commit as a `Step` program: load the newest `vN.metadata.json`, write data files, manifests, and the manifest list, then create the next `vN.metadata.json` only if absent. A create that loses the race reloads and rebases (appends, compaction when nothing it touched changed) or plans again (`LostRace`: row deletes and updates).
- The writer refuses catalog-owned tables today (`NNNNN-uuid.metadata.json`): "commit through the table's catalog instead".
- In the REST protocol the client writes data and manifest files; the server writes `metadata.json`. A commit sends requirements (preconditions) and updates (changes); 409 `CommitFailedException` means a requirement failed, and 500/502/504 mean the commit state is unknown.
- Vended credentials already give one `ObjectStore` per table that refreshes before expiry; the same store can write.

## Design

Lane: Standard (new public API, writes with vended credentials). The launch prompt spells out the scope and authorizes merge when green, so this note is an FYI and work proceeds.

User flow:

- A user opens `IcebergRestCatalog(config)` as for reads, with `withVendedCredentials` or their own store.
- `createNamespace(ns)`, then `createTable(id, columns, ...)` (partition columns, properties, optional location) makes an empty table. Writing to a table that doesn't exist yet with a create option stages the create and commits it with the first snapshot (CTAS): other readers never see an empty table.
- `catalog.writeDataset(id, rows, options)` / `newDatasetWriter(id, options)` append or overwrite with the same `ParquetDatasetWriteOptions` as a path. `deleteRows`, `updateRows`, `alterTable`, `compactTable`, and `expireSnapshots` take a table ID and behave as their `Iceberg.*` counterparts.
- `dropTable(id, purge)`, `renameTable(from, to)`, `registerTable(id, metadataLocation)`, `dropNamespace(ns)` manage the catalog.
- On success the next `loadTable` / `dataset(id)` shows the new snapshot. Failures throw `CloudException` as reads do; a lost race the writer can't win in its attempts throws, and files it wrote are deleted unless the commit state is unknown.

Decisions:

- **One commit point for every operation.** The writer keeps computing the full new metadata; for a catalog table the commit turns base-versus-new metadata into REST updates (`add-schema`, `set-current-schema`, `add-spec`, `set-default-spec`, `add-sort-order`, `set-default-sort-order`, `add-snapshot`, `set-snapshot-ref`, `remove-snapshots`, `set-properties`, `remove-properties`, `upgrade-format-version`; for a staged create also `assign-uuid` and `set-location`). Fields the server maintains (`last-updated-ms`, `snapshot-log`, `metadata-log`, `last-sequence-number`, `next-row-id`, `last-column-id`, `last-partition-id`) are not diffed. Any other change the protocol can't express fails before the POST.
- **Requirements as iceberg-java derives them:** always `assert-table-uuid`; `assert-ref-snapshot-id` for `main` (the base snapshot, or null for the first); `assert-current-schema-id` / `assert-last-assigned-field-id` with schema changes; `assert-default-spec-id` / `assert-last-assigned-partition-id` with spec changes; `assert-default-sort-order-id` with a sort-order change; `assert-create` for a staged create.
- **Write requests are never retried by the HTTP client.** Commits, creates, drops, renames, registers, and namespace calls go through a `noRetry` client, so a retried POST can't turn a landed commit into a 409.
- **409 is a lost race.** The catalog table goes down the existing path: reload through the catalog, first check whether the commit's own snapshot is already there (its response was lost), then rebase or plan again with the same rules and the same attempt limit. Concurrent writers therefore behave the same on Hadoop and REST tables. A 409 on `assert-create` is not a race: another client created the table, and the CTAS fails with "table exists" after deleting its files.
- **Unknown commit state (500, 502, 504, or a network failure after sending).** Reload and look for the commit's snapshot ID; when it isn't there, the call fails without deleting the written files, because the commit may still land. Changes without a snapshot (schema, properties, expiry) check the change itself.
- **Where files go.** Data files go under `{location}/data`, manifests and manifest lists under `{location}/metadata`, as the Hadoop writer places them, through the table's store (vended or the caller's). No `version-hint.text`; the server writes the metadata file. A table whose `write.data.path` or `write.metadata.path` points elsewhere is refused before anything is written: the writer places every file relative to the table root today, and moving that is a follow-up.
- **Vended credentials on create.** The delegation header also goes on create-table (staged or not), since CTAS writes under the location stage-create returns. `design/iceberg-rest.md`'s header rule changes to match.
- **Catalog-side operations are catalog-side.** `renameTable` moves no files; `dropTable(purge = true)` sends `purgeRequested` and lets the server delete. Expiry deletes unreferenced data, manifest, and manifest-list files after a successful commit, as iceberg-java's client does, but never metadata files: those belong to the server.
- **Streaming and one-shot writes both.** `newDatasetWriter(id)` and `writeDataset(id, rows)` share one writer, as for paths. A writer that dies before `close()` leaves unreferenced files, as on Hadoop tables; the store's credentials refresh during a long write.
- **Sync only**, like the rest of the catalog client; the async writer rejects catalog targets with a clear message.
- **Multi-table transactions** (`/transactions/commit`): left out as a follow-up. Every single-table operation above works without it.
- **Design page.** `design/iceberg-rest.md` gains a Writes section: update/requirement mapping, 409 versus unknown-state handling, file placement, and what the fake catalog checks.
- **Tests.** `FakeRestCatalog` learns commits (checks requirements, applies updates, writes the metadata file into the fake S3), staged create, drop, rename, register, and namespaces, plus a hook that commits from "another writer" between load and commit. Tests cover each operation end to end, 409 rebases and replans, unknown state, and errors, on JVM, JS, and Native.
- **Docs.** `docs/cloud/iceberg-rest.md` gets Writing sections and a new Limits line; `for-ai-agents.md` and the `uni` skill get the write API; plugin version bump.

## Alternatives and Why Not?

- **Emit REST updates directly from each operation.** Every operation (append, delete, update, compaction, expiry, alter) would need a second commit path; the diff covers all of them through one function.
- **Write the new metadata file ourselves and `registerTable` it.** Not atomic and not how servers expect commits; many catalogs reject it for existing tables.
- **Wrap iceberg-java.** JVM-only and a large dependency tree.
