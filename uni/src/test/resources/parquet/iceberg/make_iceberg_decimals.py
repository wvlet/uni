# Writes the `decimals` fixture, whose decimal precisions were widened after the first file was
# written:
#   uv run --no-project --with "pyiceberg[pyarrow,sql-sqlite]==0.12.0" python make_iceberg_decimals.py <out>
# The table is written under /tmp/uni-iceberg-decimals, which must not exist yet, then copied to
# <out>/decimals. decimals_expected.json holds the rows pyiceberg reads.
import json, os, shutil, sys
from decimal import Decimal
import pyarrow as pa
from pyiceberg.catalog.sql import SqlCatalog
from pyiceberg.schema import Schema
from pyiceberg.types import DecimalType, LongType, NestedField, StructType

out = sys.argv[1]
wh = "/tmp/uni-iceberg-decimals"
os.makedirs(wh)
os.makedirs(out, exist_ok=True)
cat = SqlCatalog("fixtures", uri=f"sqlite:///{wh}/catalog.db", warehouse=f"file://{wh}")
cat.create_namespace("db")

# Column: precision before and after
widened = {"a": (5, 9), "b": (9, 18), "c": (9, 38), "d": (18, 38), "e": (20, 38)}
t = cat.create_table("db.decimals", schema=Schema(
    NestedField(1, "id", LongType(), required=False),
    *[NestedField(2 + i, c, DecimalType(p, 2), required=False) for i, (c, (p, _)) in enumerate(widened.items())],
    NestedField(7, "s", StructType(NestedField(8, "v", DecimalType(9, 2), required=False)), required=False),
))


def rows(first, digits):
    big = {c: Decimal("9" * (digits(c) - 2) + ".99") for c in widened}
    s = Decimal("9" * (digits("s") - 2) + ".99")
    return [
        {"id": first, **big, "s": {"v": s}},
        {"id": first + 1, **{c: v.copy_negate() for c, v in big.items()}, "s": {"v": s.copy_negate()}},
        {"id": first + 2, **{c: None for c in widened}, "s": {"v": None}},
    ]


t.append(pa.Table.from_pylist(rows(1, lambda c: widened.get(c, (9, 38))[0]), schema=t.schema().as_arrow()))
with t.update_schema() as u:
    for c, (_, p) in widened.items():
        u.update_column(c, DecimalType(p, 2))
    u.update_column(("s", "v"), DecimalType(38, 2))
t.append(pa.Table.from_pylist(rows(4, lambda c: widened.get(c, (9, 38))[1]), schema=t.schema().as_arrow()))


def text(v):
    if isinstance(v, dict):
        return {k: text(x) for k, x in v.items()}
    return str(v) if isinstance(v, Decimal) else v


found = [text(r) for r in sorted(t.scan().to_arrow().to_pylist(), key=lambda r: r["id"])]
shutil.copytree(os.path.join(wh, "db", "decimals"), os.path.join(out, "decimals"))
with open(os.path.join(out, "decimals_expected.json"), "w") as f:
    json.dump(found, f, indent=1)
    f.write("\n")
