# Checks the partition values of the Iceberg tables that WriteSampleFiles writes, one for each
# partition transform, with pyiceberg:
#   ./sbt "uniJVM/Test/runMain wvlet.uni.cloud.parquet.WriteSampleFiles target/parquet-samples"
#   uv run --no-project --with "pyiceberg[pyarrow]" python uni/scripts/check-iceberg-with-pyiceberg.py target/parquet-samples
# pyiceberg computes the transform of every row again and compares it with the value the manifest
# records for the row's file. Then filters, which skip files by those values, must return the same
# rows as reading everything.
import datetime
import glob
import os
import sys

import pyarrow.parquet as pq
from pyiceberg.expressions import EqualTo, GreaterThanOrEqual, IsNull, LessThan
from pyiceberg.table import StaticTable
from pyiceberg.utils.datetime import date_to_days, datetime_to_micros

failures = []
tables = sorted(glob.glob(os.path.join(sys.argv[1], "iceberg-*")))


def physical(v):
    if isinstance(v, datetime.datetime):
        return datetime_to_micros(v)
    if isinstance(v, datetime.date):
        return date_to_days(v)
    return v


for path in tables:
    name = os.path.basename(path)
    version = open(os.path.join(path, "metadata", "version-hint.text")).read().strip()
    table = StaticTable.from_metadata(os.path.join(path, "metadata", f"v{version}.metadata.json"))
    (field,) = table.spec().fields
    column = table.schema().find_field(field.source_id)
    transform = field.transform.transform(column.field_type)
    tasks = list(table.scan().plan_files())
    partitions = set()
    for t in tasks:
        recorded = physical(t.file.partition[0])
        partitions.add(recorded)
        file = t.file.file_path.removeprefix("file://")
        for v in pq.ParquetFile(file).read(columns=[column.name]).column(0).to_pylist():
            expected = transform(physical(v))
            if expected != recorded:
                failures.append(f"{name}: {v} is in partition {recorded}, not {expected}")
    everything = table.scan().to_arrow().column(column.name).to_pylist()
    if len(everything) != 240:
        failures.append(f"{name}: {len(everything)} rows")
    values = sorted({v for v in everything if v is not None})
    pruned = 0
    for v in values[:: max(1, len(values) // 12)]:
        literal = v.isoformat() if isinstance(v, datetime.date) else v
        for predicate, matches in [
            (EqualTo(column.name, literal), lambda x: x == v),
            (GreaterThanOrEqual(column.name, literal), lambda x: x >= v),
            (LessThan(column.name, literal), lambda x: x < v),
        ]:
            scan = table.scan(row_filter=predicate)
            pruned += len(list(scan.plan_files())) < len(tasks)
            found = scan.to_arrow().num_rows
            expected = sum(1 for x in everything if x is not None and matches(x))
            if found != expected:
                failures.append(f"{name}: {predicate} returns {found} rows, not {expected}")
    nulls = table.scan(row_filter=IsNull(column.name)).to_arrow().num_rows
    if nulls != sum(1 for x in everything if x is None):
        failures.append(f"{name}: IS NULL returns {nulls} rows")
    if len(partitions) < 2 or pruned == 0:
        failures.append(f"{name}: {len(partitions)} partitions, and {pruned} filters skipped files")
    print(f"{name}: {field.transform} {len(tasks)} files, {len(partitions)} partitions, {pruned} filters skipped files")

if not tables:
    failures.append("no Iceberg sample tables")
for f in failures[:50]:
    print(f"FAIL {f}")
sys.exit(1 if failures else 0)
