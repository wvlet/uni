# Writes Arrow streams and files with pyarrow for ArrowReaderTest, each with a .json file of the
# values pyarrow sees, in the form WriteArrowSamples writes (integers, decimals as unscaled values,
# and temporal values as strings; binaries as 0x hex). Regenerate from this directory with:
#   uv run --no-project --with pyarrow==26.0.1 python make_reader_fixtures.py
import datetime
import decimal
import json

import pyarrow as pa
import pyarrow.ipc as ipc


def norm(v, t):
    if v is None:
        return None
    if pa.types.is_list(t) or pa.types.is_large_list(t):
        return [norm(x, t.value_type) for x in v]
    if pa.types.is_map(t):
        return {str(k): norm(x, t.item_type) for k, x in v}
    if pa.types.is_struct(t):
        return {f.name: norm(v[f.name], f.type) for f in t}
    if pa.types.is_boolean(t) or pa.types.is_string(t) or pa.types.is_large_string(t) or pa.types.is_string_view(t):
        return v
    if pa.types.is_integer(t):
        return str(v)
    if pa.types.is_floating(t):
        return float(v)
    if pa.types.is_binary(t) or pa.types.is_large_binary(t) or pa.types.is_fixed_size_binary(t) or pa.types.is_binary_view(t):
        return "0x" + bytes(v).hex().upper()
    if pa.types.is_decimal(t):
        return str(int(v.scaleb(t.scale, decimal.Context(prec=100))))
    raise TypeError(f"no normal form for {t}")


def storage(col):
    t = col.type
    if pa.types.is_date32(t) or pa.types.is_time32(t):
        return col.cast(pa.int32())
    if pa.types.is_time64(t) or pa.types.is_timestamp(t) or pa.types.is_duration(t):
        return col.cast(pa.int64())
    return col


def write(name, table, file=False, options=None):
    opts = options or ipc.IpcWriteOptions()
    with open(name, "wb") as out:
        if file:
            w = ipc.new_file(out, table.schema, options=opts)
        else:
            w = ipc.new_stream(out, table.schema, options=opts)
        for b in table.to_batches(max_chunksize=4):
            w.write_batch(b)
        w.close()
    cols = {f.name: storage(table.column(f.name)) for f in table.schema}
    rows = [{k: norm(c[i].as_py(), c.type) for k, c in cols.items()} for i in range(table.num_rows)]
    with open(f"{name}.json", "w") as out:
        json.dump(rows, out, indent=1, sort_keys=True)


day = datetime.date(2026, 1, 2)
ts = datetime.datetime(2026, 1, 2, 3, 4, 5, 678901)
datetimes = pa.table(
    {
        "d": pa.array([day, None, datetime.date(1969, 12, 31)], pa.date32()),
        "t_s": pa.array([0, 3600, None], pa.time32("s")),
        "t_ms": pa.array([1, None, 86399999], pa.time32("ms")),
        "t_us": pa.array([None, 2, 3], pa.time64("us")),
        "t_ns": pa.array([4, 5, 6], pa.time64("ns")),
        "ts_s": pa.array([ts, None, ts], pa.timestamp("s")),
        "ts_ms": pa.array([ts, ts, None], pa.timestamp("ms", tz="UTC")),
        "ts_us": pa.array([None, ts, ts], pa.timestamp("us", tz="Asia/Tokyo")),
        "ts_ns": pa.array([ts, ts, ts], pa.timestamp("ns")),
    }
)
write("datetime.arrows", datetimes)

point = pa.struct([("x", pa.float64()), ("tags", pa.list_(pa.string()))])
nested = pa.table(
    {
        "ints": pa.array([[1, None, 3], None, [], [4], [5, 6]], pa.list_(pa.int32())),
        "items": pa.array(
            [[{"a": 1, "b": "x"}], [], None, [{"a": None, "b": None}, {"a": 3, "b": "z"}], [{"a": 4, "b": ""}]],
            pa.list_(pa.struct([("a", pa.int64()), ("b", pa.string())])),
        ),
        "point": pa.array(
            [{"x": 0.5, "tags": ["p"]}, None, {"x": -1.0, "tags": None}, {"x": 2.0, "tags": []}, {"x": 3.0, "tags": ["q", "r"]}],
            point,
        ),
        "attrs": pa.array([[("k", 1)], [], None, [("a", None), ("b", 2)], [("c", 3)]], pa.map_(pa.string(), pa.int32())),
        "deep": pa.array([[[1], [2, 3]], [[]], None, [None, [4]], [[5]]], pa.list_(pa.list_(pa.int16()))),
    }
)
write("nested.arrows", nested)
write("nested-zstd.arrows", nested, options=ipc.IpcWriteOptions(compression="zstd"))
write("nested-lz4.arrow", nested, file=True, options=ipc.IpcWriteOptions(compression="lz4"))

wide = pa.table(
    {
        "s": pa.array([f"s{i}" * (i % 4) if i % 5 else None for i in range(20)], pa.string()),
        "l": pa.array([list(range(i % 3)) if i % 7 else None for i in range(20)], pa.list_(pa.int64())),
        "u": pa.array([i * 7 % 256 for i in range(20)], pa.uint8()),
        "u64": pa.array([2**64 - 1 - i for i in range(20)], pa.uint64()),
        "f": pa.array([i / 3 for i in range(20)], pa.float32()),
        "b": pa.array([i % 3 == 0 for i in range(20)], pa.bool_()),
    }
)
# A slice: pyarrow writes the arrays' offsets as they are, so offsets can start above 0
write("sliced.arrows", wide.slice(5, 11))

large = pa.table(
    {
        "ls": pa.array(["a", None, "ccc", ""], pa.large_string()),
        "lb": pa.array([b"\x00\x01", b"", None, b"\xff"], pa.large_binary()),
    }
)
write("large.arrows", large)

# Two chunks joined into arrays of two data buffers; pyarrow writes slices of 4 rows with whole buffers
texts = [None if i % 5 == 4 else f"value {i} " * (i % 4) for i in range(9)]
views = pa.table(
    {
        "sv": pa.concat_arrays([pa.array(texts, pa.string_view()), pa.array(texts[::-1], pa.string_view())]),
        "bv": pa.array([(t or "").encode() for t in texts + texts], pa.binary_view()),
        "l": pa.array([[t, "x"] for t in texts + texts], pa.list_(pa.string_view())),
        "short": pa.array(["a", "bc"] * 9, pa.string_view()),
    }
)
write("views.arrows", views)
write("views-zstd.arrow", views, file=True, options=ipc.IpcWriteOptions(compression="zstd"))

# 2.3 MB of data that ZSTD compresses over 1000 times, of which the slice uses 5 values
constant = pa.array(["a constant 23-byte text"] * 100_000, pa.string()).cast(pa.string_view())
write(
    "views-unused-zstd.arrows",
    pa.table({"v": constant}).slice(10, 5),
    options=ipc.IpcWriteOptions(compression="zstd"),
)

durations = pa.table({u: pa.array([1, None, -5], pa.duration(u)) for u in ["s", "ms", "us", "ns"]})
write("durations.arrows", durations)

D = decimal.Decimal
decimals = pa.table(
    {
        "d32": pa.array([D("1234567.89"), None, D("-0.01")], pa.decimal32(9, 2)),
        "d64": pa.array([D("12345678901234.5678"), D("-1"), None], pa.decimal64(18, 4)),
        "d128": pa.array([D("1" * 28 + ".0123456789"), None, D("-5")], pa.decimal128(38, 10)),
        "d128s": pa.array([D("123.45"), D("-678.90"), None], pa.decimal128(18, 2)),
        "d256": pa.array([D("9" * 45 + ".12345"), D("0"), None], pa.decimal256(50, 5)),
    }
)
write("decimals.arrow", decimals, file=True)

# The shape of a cuDF result: strings, wide decimals, dates, microsecond timestamps
gpu = pa.table(
    {
        "name": pa.array(["alpha", "beta", None, "delta"], pa.string()),
        "amount": pa.array([D("12.34"), None, D("-0.5"), D("1000000")], pa.decimal128(38, 2)),
        "day": pa.array([day, day, None, day], pa.date32()),
        "at": pa.array([ts, None, ts, ts], pa.timestamp("us")),
        "n": pa.array([1, 2, 3, None], pa.int64()),
    }
)
write("gpu-result.arrows", gpu)
print("pyarrow", pa.__version__)
