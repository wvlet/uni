# Write Iceberg partitions by year, month, day, hour, and truncate

## Goals

- Appends and row updates work on tables partitioned by `year`, `month`, `day`, `hour`, and `truncate[W]`. Today Uni refuses them, and `day(ts)` is the most common Iceberg layout.
- Uni can create such tables.

## Background

- The writer supports identity and `bucket[N]` (#1298). A row's partition value is computed from the source column, and the files keep the column.
- Reads, row deletes, and compactions already work on every transform, since they copy the partition record.
- Partition values decide which files other engines skip, so a wrong value silently loses rows in their queries.

## Design

Lane: Standard, pre-approved by the auto-goal run (item 4 of the data-files lane).

- One `IcebergTransform` describes every transform: its name in the spec, the source types it takes, its result type, and its value. The writer uses it in place of the bucket count.
- `withPartitionTransform("ts", IcebergTransform.Day)` creates a table with the transform. `withBucketBy(c, n)` becomes a shorthand for it. An append without options uses the table's spec, as now.
- Field names and folder text follow iceberg-java: `ts_day=2026-11-20`, `ts_hour=2026-11-20-10`, `name_trunc=ab`.
- Time transforms take DATE (not `hour`) and timestamps in micros or nanos, in UTC. `truncate` takes string (by code point), int, and long.
- `Overwrite` without partition options now keeps such a spec instead of dropping it.
- Rows can be sorted by the source column of a transform, since it varies within a partition.
- Checked with the values in the Iceberg spec, and by pyiceberg and DuckDB, which recompute or prune by the partition values.

## Alternatives and Why Not?

- **Only append to existing tables, with no way to create them.** The transforms would then need another engine to create the table, also for tests.
- **Several partition fields on one column** (`day(ts)`, `hour(ts)`). The writer keys a row's values by column; nothing needs it yet, and it stays an error.
- **`truncate` of decimal and binary.** Rare as partitions, and a separate Avro encoding; still a clear error.
