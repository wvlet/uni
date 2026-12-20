# Check Unity Catalog external Delta writes against a live server

## Goals

- Show that the external DELTA writes from #1356 work on a real Unity Catalog server, not only on `FakeUnityCatalog`: create a schema, register a DELTA table on an empty location, write with `Append`, `Overwrite`, and `OverwritePartitions`, read it back, and drop it.
- Answer the open question in `docs/cloud/unity-catalog.md`: does `createTable(..., "DELTA")` on an empty location work on open-source UC (and on Databricks, if a workspace is available)?
- Fix the fake, the code, or the docs wherever the server differs.
- Keep a repeatable check that a contributor or an opt-in CI job can run, outside the default test run.

## Background

- OSS Unity Catalog v0.8.0 (2026-12-10) publishes no server tarball on GitHub; it runs from a source build (`build/sbt package`, then `bin/start-uc-server`) or the `unitycatalog/unitycatalog` Docker image. This Mac has no Docker, so the local run uses a source build.
- Uni writes a `file:` location directly, with no credential call (`UnityCatalog.filesTarget`). Only `s3://`, `gs://`, and Azure locations go through `READ_WRITE` vending. A local storage root therefore checks the catalog calls and the Delta log, but not vending.
- OSS UC 0.8 vends S3-compatible storage (MinIO, versitygw) through external locations. The credentials response then carries `external_location_settings.s3_compatible` (`endpoint`, `region`, `path_style_access`). Its spec says a client that doesn't read this field must not use the credentials and must not send the requests to AWS S3.
- Uni doesn't read `external_location_settings` today. On such a table it would sign the vended keys against AWS S3, which the spec forbids. This is a real gap that only a live server shows.
- In the default `endpoint-only` mode, OSS UC vends the endpoint but no keys ("engines bring their own"). Uni's writes use vended credentials only (always-gate: credentials), and a store without vended keys signs with the user's ambient credentials, so its endpoint must be one the user chose.
- A Delta commit on an S3 store with a custom endpoint is refused unless the store sets `S3Config.conditionalWrites`, because some gateways ignore `If-None-Match`. A vended S3-compatible store has no way to set it today.
- CI already runs versitygw (S3) for env-gated integration tests such as `S3IntegrationTest`, which skip when their variables are unset.

## Design

Lane: Standard. It changes how UC credentials reach S3-compatible storage (always-gate: credentials) and adds a config option.

User flow (a contributor running the live check):

- Start OSS UC with a local storage root. For the S3 leg, also start versitygw, set `server.s3-compatible-storage.static-key-vending=static-key` and `server.credential-encryption-key` in `server.properties`, and run a setup script (curl against the UC REST API) that creates the bucket's storage credential and external location. Uni gets no API for credentials or external locations.
- Set `UNI_UC_TEST_URI` (and the S3 variables for the S3 leg), then run `./sbt "uniJVM/testOnly *UnityCatalogLiveTest"`. Without the variables the test reports itself skipped, so the default run never needs a server.
- The test creates a uniquely named schema and DELTA tables, writes Append, Overwrite, and OverwritePartitions, reads each version back through `UnityCatalog.readDataset`, checks the `_delta_log` versions, then drops the tables and the schema, and deletes the written folder or prefix (dropping an external table keeps its files), in a `finally`.
- Where the UC CLI is built, a script also lists the table through `bin/uc table read`; Spark is not required.

Code changes (only those the live server proves are needed):

- Read `external_location_settings.s3_compatible` from the credentials response into the store's endpoint, region, and path style. Vended keys then go to the location's endpoint, never AWS S3.
- An `s3_compatible` vend without keys (`endpoint-only`): fail with `NoCredentials` for reads and writes, naming the server setting (`static-key` or `role_arn`) that vends keys. Uni never signs ambient credentials to an endpoint the catalog chose. This narrows the documented read fallback (design/unity-catalog.md "Credentials": a read with nothing vended uses the default store) for this one case, a public read change that the docs, `for-ai-agents.md`, and the skill record.
- Delta commits to a vended S3-compatible store: refused as today unless the user opts in with a new `UnityCatalogConfig.withS3ConditionalWrites(true)`, stating that their storage honors `If-None-Match`. AWS S3, GCS, and Azure stay trusted without it. The refusal message names this option for vended stores, not `S3Config.withConditionalWrites`, which users can't reach there.
- Whether versitygw honors `If-None-Match: *` is checked in the live run before the test relies on it; if it doesn't, the S3 leg checks the refusal instead of the commit.
- `FakeUnityCatalog` gains the `external_location_settings` response, and any other difference the live run finds (for example the response to `createTable` on an empty DELTA location, or the `DELETE` semantics).

CI:

- An opt-in job, run on dispatch or on a pull request labeled `uc-live` (never by default), starts the `unitycatalog/unitycatalog:v0.8.0` image (tag checked on Docker Hub) with the same `server.properties` and setup script, plus versitygw, then runs `UnityCatalogLiveTest` on the JVM. The local run uses a source build of the same tag, since this Mac has no Docker. Unit tests on JVM, JS, and Native stay network-free.

Docs:

- With the code changes: `docs/cloud/unity-catalog.md` gets the answer to the empty-location question, S3-compatible storage on OSS UC, and the new option; `design/unity-catalog.md` and `design/testing.md` get the vending rules and how to run the live check.
- If the live run shows no code change is needed (for example you choose to split the S3 gap off), I report the findings and ask before recording them in `design/unity-catalog.md`. `for-ai-agents.md` and the uni skill, with a plugin version bump, when the public behavior changes.

Databricks:

- Skipped (no workspace available). The docs keep the fallback wording for Databricks; `UNI_UC_TEST_TOKEN` lets someone run the same test against a workspace later, with the token never printed.

## Alternatives and Why Not?

- **Local storage root only:** checks the catalog and the Delta log, but never the vending path where the real gap is.
- **Trust every vended S3-compatible endpoint for conditional writes:** some gateways ignore `If-None-Match`, and a silently overwritten commit corrupts the table.
- **Fall back to ambient credentials for `endpoint-only`:** would sign the user's own keys to an endpoint chosen by the catalog server.
- **Run the live check in every PR:** building or pulling UC adds minutes and a moving external dependency to every run.
