# Writes the `nested` fixture, whose struct fields changed after the first file was written:
#   uv run --no-project --with "pyiceberg[pyarrow,sql-sqlite]==0.12.0" python make_iceberg_nested.py <out>
# The table is written under /tmp/uni-iceberg-nested, which must not exist yet, then copied to
# <out>/nested. nested_expected.json holds the rows pyiceberg reads.
import json, os, shutil, sys
import pyarrow as pa
from pyiceberg.catalog.sql import SqlCatalog
from pyiceberg.schema import Schema
from pyiceberg.types import IntegerType, ListType, LongType, MapType, NestedField, StringType, StructType

out = sys.argv[1]
wh = "/tmp/uni-iceberg-nested"
os.makedirs(wh)
os.makedirs(out, exist_ok=True)
cat = SqlCatalog("fixtures", uri=f"sqlite:///{wh}/catalog.db", warehouse=f"file://{wh}")
cat.create_namespace("db")


def struct(first):
    return StructType(
        NestedField(first, "x", IntegerType(), required=False),
        NestedField(first + 1, "gone", StringType(), required=False),
        NestedField(first + 2, "old", StringType(), required=False),
        NestedField(first + 3, "again", StringType(), required=False),
    )


t = cat.create_table("db.nested", schema=Schema(
    NestedField(1, "id", LongType(), required=False),
    NestedField(2, "s", struct(10), required=False),
    NestedField(3, "items", ListType(20, struct(21), element_required=False), required=False),
    NestedField(4, "attrs", MapType(30, StringType(), 31, struct(32), value_required=False), required=False),
))
before = {"x": 1, "gone": "g", "old": "o", "again": "first"}
t.append(pa.Table.from_pylist([
    {"id": 1, "s": before, "items": [before, None], "attrs": [("k", before)]},
    {"id": 2, "s": None, "items": [], "attrs": []},
], schema=t.schema().as_arrow()))

for path in [("s",), ("items", "element"), ("attrs", "value")]:
    with t.update_schema() as u:
        u.update_column(path + ("x",), LongType())
        u.delete_column(path + ("gone",))
        u.rename_column(path + ("old",), "new")
        u.delete_column(path + ("again",))
    with t.update_schema() as u:
        u.add_column(path + ("again",), StringType())
after = {"x": 1 << 40, "new": "n", "again": "second"}
t.append(pa.Table.from_pylist([
    {"id": 3, "s": after, "items": [after], "attrs": [("k", after)]},
], schema=t.schema().as_arrow()))

rows = sorted(t.scan().to_arrow().to_pylist(), key=lambda r: r["id"])
for r in rows:
    r["attrs"] = None if r["attrs"] is None else dict(r["attrs"])
shutil.copytree(os.path.join(wh, "db", "nested"), os.path.join(out, "nested"))
with open(os.path.join(out, "nested_expected.json"), "w") as f:
    json.dump(rows, f, indent=1)
    f.write("\n")
