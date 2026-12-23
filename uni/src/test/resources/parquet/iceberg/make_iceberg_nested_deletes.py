# Writes the `nested_deletes` fixture, whose equality deletes are keyed on struct fields:
#   uv run --no-project --with "pyiceberg[pyarrow,sql-sqlite]==0.12.0" --with fastavro \
#     python make_iceberg_nested_deletes.py <out>
# The table is written under /tmp/uni-iceberg-nested-deletes, which must not exist yet, then copied
# to <out>/nested_deletes. pyiceberg writes the data; it has no equality deletes, so pyarrow writes
# those (with Iceberg's field IDs) and a snapshot that lists them is added by hand. iceberg-java 1.12
# (IcebergGenerics) reads rows 2, 4, and 8. DuckDB's iceberg_scan is no reference here: it takes the
# keys of struct fields as null.
import glob, json, os, shutil, sys, uuid
import fastavro
import pyarrow as pa
import pyarrow.parquet as pq
from pyiceberg.catalog.sql import SqlCatalog
from pyiceberg.schema import Schema
from pyiceberg.types import IntegerType, LongType, NestedField, StringType, StructType

out = sys.argv[1]
wh = "/tmp/uni-iceberg-nested-deletes"
os.makedirs(wh)
cat = SqlCatalog("fixtures", uri=f"sqlite:///{wh}/catalog.db", warehouse=f"file://{wh}")
cat.create_namespace("db")
t = cat.create_table("db.nested_deletes", schema=Schema(
    NestedField(1, "id", LongType(), required=False),
    NestedField(2, "s", StructType(
        NestedField(3, "x", IntegerType(), required=False),
        NestedField(4, "name", StringType(), required=False),
        NestedField(5, "deep", StructType(NestedField(6, "k", LongType(), required=False)), required=False),
    ), required=False),
), properties={"format-version": "2"})
t.append(pa.Table.from_pylist([
    {"id": 1, "s": {"x": 1, "name": "a", "deep": {"k": 10}}},
    {"id": 2, "s": {"x": 2, "name": "b", "deep": {"k": 20}}},
    {"id": 3, "s": None},
    {"id": 4, "s": {"x": None, "name": "d", "deep": None}},
    {"id": 5, "s": {"x": 5, "name": "e", "deep": {"k": 50}}},
], schema=t.schema().as_arrow()))
# The first file has an int `x` and the struct's old field name
with t.update_schema() as u:
    u.update_column(("s", "x"), LongType())
    u.rename_column(("s", "deep"), "inner")
t.append(pa.Table.from_pylist([
    {"id": 6, "s": {"x": 1 << 40, "name": "f", "inner": {"k": 60}}},
    {"id": 7, "s": {"x": 1, "name": "g", "inner": {"k": 70}}},
    {"id": 8, "s": {"x": 8, "name": "h", "inner": {"k": 80}}},
], schema=t.schema().as_arrow()))

root = os.path.join(wh, "db", "nested_deletes")
loc = f"file://{root}"
metas = sorted(glob.glob(f"{root}/metadata/*.metadata.json"))
meta = json.load(open(metas[-1]))
snap = next(s for s in meta["snapshots"] if s["snapshot-id"] == meta["current-snapshot-id"])
seq = meta["last-sequence-number"] + 1
snapshot_id = 4000000000000000004


def field(name, type, id):
    return pa.field(name, type, metadata={b"PARQUET:field_id": str(id).encode()})


def delete_file(name, columns, rows):
    pq.write_table(pa.Table.from_pylist(rows, schema=pa.schema(columns)), f"{root}/data/{name}")
    return name, len(rows)


x = field("s", pa.struct([field("x", pa.int64(), 3)]), 2)
id_k = [field("id", pa.int64(), 1), field("s", pa.struct([field("inner", pa.struct([field("k", pa.int64(), 6)]), 5)]), 2)]
deletes = [
    # Rows 1 and 7 by an int and a long 1, row 6, and row 3 by its null struct, but not row 4, whose
    # struct has a null x
    (delete_file("eq-x.parquet", [x], [{"s": {"x": 1}}, {"s": {"x": 1 << 40}}, {"s": None}]), [3]),
    # Row 3 again, and row 5; (2, 21) matches no row
    (delete_file("eq-id-k.parquet", id_k, [
        {"id": 3, "s": None}, {"id": 5, "s": {"inner": {"k": 50}}}, {"id": 2, "s": {"inner": {"k": 21}}},
    ]), [1, 6]),
]

r = fastavro.reader(open(f"{root}/metadata/{snap['manifest-list'].split('/')[-1]}", "rb"))
list_schema, listed = r.writer_schema, list(r)
r = fastavro.reader(open(f"{root}/metadata/{listed[0]['manifest_path'].split('/')[-1]}", "rb"))
schema = r.writer_schema
data_file_fields = next(f["type"] for f in schema["fields"] if f["name"] == "data_file")["fields"]
# The IDs are ints in Iceberg's spec, but longs in pyiceberg's schema, which iceberg-java can't read
next(f for f in data_file_fields if f["name"] == "equality_ids")["type"][1]["items"] = "int"
avro_meta = {k: v for k, v in r.metadata.items() if not k.startswith("avro.")} | {"content": "deletes"}
data_file = next(iter(r))["data_file"]
path = f"{root}/metadata/eq-m0.avro"
with open(path, "wb") as f:
    fastavro.writer(f, schema, [{
        "status": 1, "snapshot_id": snapshot_id, "sequence_number": None, "file_sequence_number": None,
        "data_file": {k: None for k in data_file} | {
            "content": 2, "file_path": f"{loc}/data/{name}", "file_format": "PARQUET", "partition": {},
            "record_count": rows, "file_size_in_bytes": os.path.getsize(f"{root}/data/{name}"), "equality_ids": ids,
        },
    } for (name, rows), ids in deletes], codec="deflate", metadata=avro_meta)
manifest = listed[0] | {
    "manifest_path": f"{loc}/metadata/eq-m0.avro", "manifest_length": os.path.getsize(path), "content": 1,
    "added_snapshot_id": snapshot_id, "sequence_number": seq, "min_sequence_number": seq,
    "added_files_count": 2, "existing_files_count": 0, "deleted_files_count": 0,
    "added_rows_count": 6, "existing_rows_count": 0, "deleted_rows_count": 0,
}
with open(f"{root}/metadata/snap-eq.avro", "wb") as f:
    fastavro.writer(f, list_schema, listed + [manifest], codec="deflate")

ts = snap["timestamp-ms"] + 1
meta["snapshots"].append({
    "sequence-number": seq, "snapshot-id": snapshot_id, "parent-snapshot-id": snap["snapshot-id"], "timestamp-ms": ts,
    "summary": {"operation": "delete"}, "manifest-list": f"{loc}/metadata/snap-eq.avro", "schema-id": meta["current-schema-id"],
})
meta.update({
    "last-sequence-number": seq, "last-updated-ms": ts, "current-snapshot-id": snapshot_id,
    "refs": {"main": {"snapshot-id": snapshot_id, "type": "branch"}},
})
meta["snapshot-log"].append({"timestamp-ms": ts, "snapshot-id": snapshot_id})
newest = f"{root}/metadata/{len(metas):05d}-{uuid.uuid4()}.metadata.json"
with open(newest, "w") as f:
    json.dump(meta, f)

shutil.copytree(root, os.path.join(out, "nested_deletes"))
