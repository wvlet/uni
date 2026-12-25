# Iceberg: a slow commit must not land on an expired metadata version

## Goals

- A write to an Iceberg table at a path that reports success is in the table's history. Otherwise it fails.

## Background

- A commit creates `metadata/v{N+1}.metadata.json` only if it is absent, and readers take the highest version.
- `Iceberg.expireSnapshots` deletes old versions. A writer that read version N before the expiry can then create version N+1 a second time. The create succeeds, the write reports success, and nobody reads it.
- An append usually fails in that case, because the manifest list that it reads is deleted too. It is lost when the expiry runs between that read and the create. Schema changes and expiries have the same hole.
- Tables in a catalog aren't affected: the catalog compares the metadata.

## Design

- Lane: Express (work item, no public API change).
- Before the first create, list the versions. If there is a newer one, the write lost the race and rebases, as after a refused create.
- After a create, list them again. If there is no newer one, the commit landed, since an expiry never deletes the newest version.
- Otherwise the newest metadata decides: it has the write's snapshot, or its log says when that version was made. If neither tells, the commit is unknown: it fails and keeps its files.
- The same rule decides after a lost response, where a missing snapshot was taken for a commit that didn't land.
- Cost: two more LIST requests per commit.

## Alternatives and Why Not?

- Let an expiry keep recent metadata files: only makes the loss unlikely, and other engines expire snapshots too.
- Only the listing after the create: correct, but a slow writer would then often fail where it can retry.
- Delete the version that was created again: nothing reads it, and deleting it could race with another writer.
