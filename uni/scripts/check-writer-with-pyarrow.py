# Reads the Parquet samples that WriteSampleFiles writes with pyarrow. Checks every value against
# the values handed to the writer (the .json file of each set), and the statistics of every row
# group and column against bounds computed here from those values, and the page CRCs:
#   ./sbt "uniJVM/Test/runMain wvlet.uni.cloud.parquet.WriteSampleFiles target/parquet-samples"
#   uv run --no-project --with pyarrow python uni/scripts/check-writer-with-pyarrow.py target/parquet-samples
import decimal
import glob
import json
import math
import os
import struct
import sys

import pyarrow as pa
import pyarrow.parquet as pq

decimal.getcontext().prec = 100
d = sys.argv[1]

# Columns whose type has no defined order: a null count, and no min or max. pyarrow hides bounds of
# some of these types even if the footer has them, so check-writer-with-duckdb.sh checks them too.
UNORDERED = {"ts_flba12", "interval", "geom", "geog"}
# The writer leaves out bounds over this length
MAX_BOUND = 64
failures = []


def fail(message):
    failures.append(message)


def plain(v, t):
    """A pyarrow scalar as the hex of its PLAIN bytes, as TypeSamples writes it, or None"""
    if not v.is_valid:
        return None
    if isinstance(t, pa.BaseExtensionType):
        return plain(v.value, t.storage_type)
    if pa.types.is_list(t):
        return [plain(x, t.value_type) for x in v.values]
    if pa.types.is_struct(t):
        return {f.name: plain(v[f.name], f.type) for f in t}
    if pa.types.is_boolean(t):
        b = bytes([v.as_py()])
    elif pa.types.is_float16(t):
        b = struct.pack("<e", v.as_py())
    elif pa.types.is_float32(t):
        b = struct.pack("<f", v.as_py())
    elif pa.types.is_float64(t):
        b = struct.pack("<d", v.as_py())
    elif pa.types.is_decimal(t):
        return str(int(v.as_py().scaleb(t.scale)))
    elif pa.types.is_temporal(t):
        # .value, as as_py() has no nanoseconds
        return str(v.value)
    elif pa.types.is_integer(t):
        return str(v.as_py())
    elif pa.types.is_string(t):
        b = v.as_py().encode()
    else:
        b = bytes(v.as_py())
    return b.hex()


def canonical(h, t, physical):
    """A value of the JSON file in the form plain() gives"""
    if h is None:
        return None
    if isinstance(t, pa.BaseExtensionType):
        return canonical(h, t.storage_type, physical)
    if pa.types.is_list(t):
        return [canonical(x, t.value_type, physical) for x in h]
    if pa.types.is_struct(t):
        return {f.name: canonical(h[f.name], f.type, physical) for f in t}
    if pa.types.is_decimal(t):
        order = "little" if physical in ("INT32", "INT64") else "big"
        return str(int.from_bytes(bytes.fromhex(h), order, signed=True))
    if pa.types.is_temporal(t):
        return str(int.from_bytes(bytes.fromhex(h), "little", signed=True))
    if pa.types.is_integer(t):
        signed = pa.types.is_signed_integer(t)
        return str(int.from_bytes(bytes.fromhex(h), "little", signed=signed))
    return h


FLOATS = {"f16": "<e", "f32": "<f", "f64": "<d", "list_f16": "<e"}


def number(h, name):
    return struct.unpack(FLOATS[name], bytes.fromhex(h))[0]


def same(a, b, name):
    """Equal by bytes, except that every NaN is the same (Python may change a NaN's payload)"""
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(same(x, y, name) for x, y in zip(a, b))
    if name in FLOATS and isinstance(a, str) and isinstance(b, str) and a != b:
        return math.isnan(number(a, name)) and math.isnan(number(b, name))
    return a == b


def sort_key(h, name, column):
    """What the Parquet spec compares for a value given as PLAIN hex, or None for a NaN"""
    b = bytes.fromhex(h)
    logical = column.logical_type.type
    if name in FLOATS:
        v = number(h, name)
        return None if math.isnan(v) else v
    if column.physical_type in ("INT32", "INT64"):
        signed = not (logical == "INT" and "isSigned=false" in str(column.logical_type))
        return int.from_bytes(b, "little", signed=signed)
    if column.physical_type == "BOOLEAN":
        return b[0]
    if logical == "DECIMAL":
        return int.from_bytes(b, "big", signed=True)
    return b


def raw_hex(v, physical):
    """A bound as pyarrow gives it (raw) as PLAIN hex"""
    if isinstance(v, bytes):
        return v.hex()
    if physical == "BOOLEAN":
        return bytes([v]).hex()
    if physical in ("FLOAT", "DOUBLE"):
        return struct.pack("<f" if physical == "FLOAT" else "<d", v).hex()
    return v.to_bytes(4 if physical == "INT32" else 8, "little", signed=True).hex()


def leaves(values, path):
    """The values of a leaf column, with a None for each null or empty list, as it is stored"""
    if path.endswith(".list.element"):
        for v in values:
            yield from v if v else [None]
    elif "." in path:
        child = path.split(".")[1]
        for v in values:
            yield None if v is None else v[child]
    else:
        yield from values


def check_statistics(where, path, column, meta, values):
    s = meta.statistics
    if s is None:
        return fail(f"{where}: no statistics")
    nulls = sum(v is None for v in values)
    if not s.has_null_count or s.null_count != nulls:
        fail(f"{where}: null count {s.null_count}, expected {nulls}")
    name = path.split(".")[0]
    present = [v for v in values if v is not None]
    keyed = [(k, v) for v in present if (k := sort_key(v, name, column)) is not None]
    expected = None
    if keyed and name not in UNORDERED:
        lo = min(keyed, key=lambda kv: kv[0])
        hi = max(keyed, key=lambda kv: kv[0])
        if name in FLOATS:
            # -0.0 and +0.0 compare equal, so a zero bound is the one that covers both
            fmt = FLOATS[name]
            expected = (
                struct.pack(fmt, -0.0 if lo[0] == 0 else lo[0]).hex(),
                struct.pack(fmt, 0.0 if hi[0] == 0 else hi[0]).hex(),
            )
        elif max(len(lo[1]), len(hi[1])) // 2 <= MAX_BOUND:
            expected = (lo[1], hi[1])
    actual = None
    if s.has_min_max:
        p = meta.physical_type
        actual = (raw_hex(s.min_raw, p), raw_hex(s.max_raw, p))
    if name == "dec_bytes" and actual and expected:
        # Compared by value, as the bytes of a variable-length decimal aren't unique
        actual = tuple(sort_key(x, name, column) for x in actual)
        expected = tuple(sort_key(x, name, column) for x in expected)
    if actual != expected:
        fail(f"{where}: min/max {actual}, expected {expected}")


def check_crcs(name, path, meta):
    """pyarrow accepts pages without a CRC, so flip the last byte of column chunks: it must notice"""
    with open(path, "rb") as f:
        original = f.read()
    # Two row groups are enough, and a sample has up to 65
    for g in range(min(meta.num_row_groups, 2)):
        for k in range(meta.num_columns):
            column = meta.row_group(g).column(k)
            start = column.data_page_offset
            if column.has_dictionary_page:
                start = min(start, column.dictionary_page_offset)
            damaged = bytearray(original)
            damaged[start + column.total_compressed_size - 1] ^= 1
            f = pq.ParquetFile(pa.BufferReader(bytes(damaged)), page_checksum_verification=True)
            try:
                f.read_row_group(g, columns=[column.path_in_schema])
                fail(f"{name} group {g} {column.path_in_schema}: no page CRC")
            except Exception as e:
                if "CRC" not in str(e):
                    fail(f"{name} group {g} {column.path_in_schema}: no CRC check: {e}")


def check_file(path, values):
    name = os.path.basename(path)
    # Reading fails on a page whose CRC doesn't match its bytes
    f = pq.ParquetFile(path, page_checksum_verification=True)
    meta = f.metadata
    table = f.read()
    n = len(next(iter(values.values())))
    if table.num_rows != n:
        return fail(f"{name}: {table.num_rows} rows, expected {n}")
    if table.column_names != list(values):
        return fail(f"{name}: columns {table.column_names}, expected {list(values)}")
    table.validate(full=True)
    for c in table.column_names:
        col = table.column(c)
        # Only leaf columns at the top level need the physical type
        physical = next(
            meta.schema.column(k).physical_type
            for k in range(meta.num_columns)
            if meta.schema.column(k).path.split(".")[0] == c
        )
        for row, (a, e) in enumerate(zip(col, values[c])):
            a, e = plain(a, col.type), canonical(e, col.type, physical)
            if not same(a, e, c):
                fail(f"{name} row {row} {c}: pyarrow {a!r}, written {e!r}")
                break
    bounds = omitted = row = 0
    for g in range(meta.num_row_groups):
        group = meta.row_group(g)
        for k in range(meta.num_columns):
            column = meta.schema.column(k)
            top = values[column.path.split(".")[0]][row : row + group.num_rows]
            leaf = list(leaves(top, column.path))
            check_statistics(f"{name} group {g} {column.path}", column.path, column, group.column(k), leaf)
            if group.column(k).statistics and group.column(k).statistics.has_min_max:
                bounds += 1
            else:
                omitted += 1
        row += group.num_rows
    check_crcs(name, path, meta)
    print(f"{name}: {n} rows, {meta.num_row_groups} row groups, {bounds} bounds, {omitted} omitted")
    return meta.num_row_groups


codecs = ["uncompressed", "snappy", "gzip", "lz4_raw", "zstd"]
for prefix in ["types", "single"]:
    values = json.load(open(f"{d}/{prefix}.json"))
    for codec in codecs:
        for encoding in ["dict", "nodict"]:
            path = f"{d}/{prefix}-{codec}-{encoding}.parquet"
            groups = check_file(path, values)
            # The files must exercise what their names say
            meta = pq.ParquetFile(path).metadata
            chunks = [
                meta.row_group(g).column(k)
                for g in range(meta.num_row_groups)
                for k in range(meta.num_columns)
            ]
            used = {c.compression for c in chunks}
            if len(used) != 1 or codec.split("_")[0].upper() not in used.pop():
                fail(f"{path}: not compressed with {codec}")
            if any(c.has_dictionary_page for c in chunks) != (encoding == "dict"):
                fail(f"{path}: not {encoding}")
            if groups is not None and groups < 3:
                fail(f"{path}: {groups} row groups, expected several")
check_file(f"{d}/bson-snappy-dict.parquet", json.load(open(f"{d}/bson.json")))

f = pq.ParquetFile(f"{d}/float16.parquet")
s = f.metadata.row_group(0).column(0).statistics
if (s.min_raw, s.max_raw) != (struct.pack("<e", 0.1), struct.pack("<e", 5.0)):
    fail(f"float16.parquet: min/max {s.min_raw} {s.max_raw}")
if [struct.pack("<e", v.as_py()) for v in f.read().column(0)] != [
    struct.pack("<e", v) for v in (1.0, 5.0, 0.1, 1.1)
]:
    fail("float16.parquet: values differ")

for message in failures[:50]:
    print("FAIL ", message)
if failures:
    sys.exit(f"{len(failures)} checks failed")
print("All Parquet samples read with pyarrow", pa.__version__)
