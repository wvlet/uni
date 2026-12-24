# Iceberg partition names that Avro doesn't allow

## Goals

- Other engines read tables that Uni partitions by a column such as `event-date`.
- Uni reads the partition values that other engines wrote for such a column.

## Background

- Avro names allow letters, digits, and `_`. iceberg-java and pyiceberg write `event-date` into a manifest as `event_x2Ddate` and keep the original in `iceberg-field-name`.
- Uni writes `event-date` as it is. DuckDB 2.0.1 refuses the file ("Invalid Avro identifier"). iceberg-java 1.11.0 and pyiceberg 0.12.0 read it.
- Uni looks for `event-date` in manifests of other engines, doesn't find it, and returns null for the whole column.

## Design

- Lane: pre-approved by the user on 2026-12-23, so work proceeds.
- `Avro.write` sanitizes field names as iceberg-java does, and `Avro.read` gives fields their original names. Everything between them keeps using the original names.
- A manifest that Uni wrote before is still read, and gets sanitized names when a commit rewrites it.
- The sample tables that CI checks with pyiceberg and DuckDB get one partitioned by `event-date`.

## Alternatives and Why Not?

- Sanitize only in `IcebergWrite.partitionAvroType`: rewritten manifests copy the old schema, so they would keep the bad names.
- Match partition fields by field ID: every user of a partition record would need the IDs, and no known writer leaves out `iceberg-field-name`.
