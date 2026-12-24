#!/usr/bin/env bash
# Checks that DuckDB reads the files Uni writes, with the expected value in every column.
# The JVM CI job runs it, then check-writer-with-pyarrow.py on the same files. Committed Scala tests
# do not need DuckDB.
#
# Needs DuckDB 2.0 or later (FLOAT16, GEOMETRY, GEOGRAPHY, and 12-byte TIMESTAMP columns).
#
# Usage (from the repository root): uni/scripts/check-writer-with-duckdb.sh [duckdb]
#   with the version CI uses, from PyPI:
#   uv run --no-project --with duckdb-cli==<version> uni/scripts/check-writer-with-duckdb.sh
set -euo pipefail

DUCKDB="${1:-duckdb}"
# DuckDB changes its output format for AI agents; the checks compare plain CSV
unset AI_AGENT
DIR="target/parquet-samples"

./sbt "uniJVM/Test/runMain wvlet.uni.cloud.parquet.WriteSampleFiles ${DIR}"

# Order.sample(i) in WriterTest.scala, recomputed in SQL. Each line counts the rows whose column
# differs from the expected value; every count must be 0.
orders_check() {
  local file="$1"
  "${DUCKDB}" -csv -noheader <<SQL
WITH t AS (SELECT * FROM '${file}'),
e AS (
  SELECT *,
    lower(lpad(to_hex(id::UBIGINT), 16, '0')) AS m,
    CASE WHEN id = 0 THEN repeat('0', 16)
         ELSE lower(to_hex((18446744073709551616::HUGEINT - id)::UBIGINT)) END AS l
  FROM t
)
SELECT
  count(*) = 300 AS row_count,
  count(*) FILTER (WHERE i32 IS DISTINCT FROM id * 3 - 100) AS i32,
  count(*) FILTER (WHERE i16 IS DISTINCT FROM id % 300) AS i16,
  count(*) FILTER (WHERE i8 IS DISTINCT FROM id % 100 - 50) AS i8,
  count(*) FILTER (WHERE f IS DISTINCT FROM (id / 4.0)::FLOAT) AS f,
  count(*) FILTER (WHERE d IS DISTINCT FROM id * 0.5) AS d,
  count(*) FILTER (WHERE flag IS DISTINCT FROM (id % 3 = 0)) AS flag,
  count(*) FILTER (WHERE name IS DISTINCT FROM 'name-' || (id % 17)) AS name,
  count(*) FILTER (WHERE note IS DISTINCT FROM CASE WHEN id % 4 = 0 THEN NULL ELSE 'note ' || id END) AS note,
  count(*) FILTER (WHERE ts IS DISTINCT FROM
    TIMESTAMPTZ '2026-01-01 00:00:00+00' + to_seconds(id) + to_microseconds(id)) AS ts,
  count(*) FILTER (WHERE uuid::VARCHAR IS DISTINCT FROM
    substr(m, 1, 8) || '-' || substr(m, 9, 4) || '-' || substr(m, 13, 4) || '-' ||
    substr(l, 1, 4) || '-' || substr(l, 5, 12)) AS uuid,
  count(*) FILTER (WHERE amount IS DISTINCT FROM (id * 1.25 - 50)::DECIMAL(38, 18)) AS amount,
  count(*) FILTER (WHERE color IS DISTINCT FROM ['Red', 'Green', 'Blue'][id % 3 + 1]) AS color,
  count(*) FILTER (WHERE tags IS DISTINCT FROM list_transform(range(id % 4), lambda x: 't' || x)) AS tags,
  count(*) FILTER (WHERE scores IS DISTINCT FROM
    list_transform(range(id % 3), lambda x: CASE WHEN x = 1 THEN NULL ELSE (x * id)::INT END)) AS scores,
  count(*) FILTER (WHERE attrs::VARCHAR IS DISTINCT FROM
    map_from_entries(list_transform(range(id % 3), lambda x: {'key': 'k' || x, 'value': x::INT}))::VARCHAR) AS attrs,
  count(*) FILTER (WHERE optAttrs::VARCHAR IS DISTINCT FROM
    CASE WHEN id % 5 = 0 THEN NULL ELSE MAP {'a': 'v' || id, 'b': NULL::VARCHAR} END::VARCHAR) AS opt_attrs,
  count(*) FILTER (WHERE address IS DISTINCT FROM
    {'city': 'city' || (id % 5), 'zip': CASE WHEN id % 2 = 0 THEN (10000 + id)::VARCHAR END}) AS address,
  count(*) FILTER (WHERE billing IS DISTINCT FROM
    CASE WHEN id % 3 <> 0 THEN {'city': 'billing', 'zip': NULL::VARCHAR} END) AS billing,
  count(*) FILTER (WHERE items IS DISTINCT FROM list_transform(range(id % 3),
    lambda x: {'name': 'item' || x, 'qty': (x + 1)::INT, 'price': (x + 0.5)::DECIMAL(38, 18)})) AS items,
  count(*) FILTER (WHERE matrix IS DISTINCT FROM
    CASE WHEN id % 6 = 0 THEN NULL ELSE [[id, id + 1], []::BIGINT[], [-1]] END) AS matrix
FROM e;
SQL
}

status=0
check() {
  local name="$1" result="$2" expected="$3"
  if [[ "${result}" == "${expected}" ]]; then
    echo "ok    ${name}"
  else
    echo "FAIL  ${name}: got ${result}, expected ${expected}"
    status=1
  fi
}

ZEROS="true$(printf ',0%.0s' {1..20})"
for f in orders orders-uncompressed orders-lz4_raw orders-zstd orders-gzip orders-plain \
  orders-{uncompressed,snappy,lz4_raw,zstd,gzip}-nodict; do
  check "${f}" "$(orders_check "${DIR}/${f}.parquet")" "${ZEROS}"
done

check "fallback" "$("${DUCKDB}" -csv -noheader -c "
  SELECT count(*), count(DISTINCT name), sum(id),
         bool_and(name = 'distinct-value-' || id)
  FROM '${DIR}/fallback.parquet'")" "20000,20000,199990000,true"

check "records" "$("${DUCKDB}" -csv -noheader -c "
  SELECT string_agg(concat_ws('|', id, name, epoch_ms(ts), day, price, doc), ';' ORDER BY id)
  FROM '${DIR}/records.parquet'")" \
  '"1|aina|1770091506789|2026-01-31|12.34|{""a"":1};2|leo|-0.50;3;4|x|0|1970-01-02|1.00|[1,2]"'

# Statistics: DuckDB skips row groups by min/max, so a selective filter reads less
check "statistics" "$("${DUCKDB}" -csv -noheader -c "
  SELECT stats_min, stats_max, stats_null_count
  FROM parquet_metadata('${DIR}/fallback.parquet')
  WHERE path_in_schema = 'id' AND row_group_id = 0")" "0,$(( $("${DUCKDB}" -csv -noheader -c "
  SELECT row_group_num_rows FROM parquet_metadata('${DIR}/fallback.parquet')
  WHERE path_in_schema = 'id' AND row_group_id = 0") - 1 )),0"

# Delta Lake: DuckDB's delta extension (delta-kernel-rs) reads the table WriteSampleFiles wrote in
# three versions: 50 odd ids in a partition with escaped characters, 50 `us` rows, and the `jp`
# partition replaced by ids 200-209. The filter skips files by the stats in the log.
check "delta" "$("${DUCKDB}" -csv -noheader -c "
  INSTALL delta; LOAD delta;
  SELECT count(*), sum(id), count(*) FILTER (WHERE part = 'a:b %c é'),
         (SELECT count(*) FROM delta_scan('${DIR}/delta-events') WHERE id >= 140)
  FROM delta_scan('${DIR}/delta-events')")" "110,10770,50,20"

# The checkpoint Uni wrote at version 10 is the only way to read the table: the commits up to it are
# deleted. 50 `us` rows, the `jp` partition replaced by 5 rows, then 10 `kr` rows.
check "delta checkpoint" "$("${DUCKDB}" -csv -noheader -c "
  INSTALL delta; LOAD delta;
  SELECT count(*), sum(id), count(*) FILTER (WHERE part = 'jp')
  FROM delta_scan('${DIR}/delta-checkpoint')")" "65,6555,5"

# Iceberg: a table for each partition transform. DuckDB skips files by their partition values, so a
# filter on the source column must count the same rows as it does on a copy of the whole table.
for table in "${DIR}"/iceberg-*; do
  name="$(basename "${table}")"
  column="${name#iceberg-}"
  column="${column%-repartitioned}"
  column="\"${column%-*}\""
  scan="iceberg_scan('${table}/metadata/v$(cat "${table}/metadata/version-hint.text").metadata.json')"
  same=""
  for filter in "${column} = getvariable('x')" "${column} < getvariable('x')" "${column} IS NULL"; do
    same+=", (SELECT count(*) FROM ${scan} WHERE ${filter}) = (SELECT count(*) FROM t WHERE ${filter})"
  done
  check "${name}" "$("${DUCKDB}" -csv -noheader -c "
    INSTALL iceberg; LOAD iceberg;
    CREATE TABLE t AS SELECT * FROM ${scan};
    SET VARIABLE x = (SELECT quantile_disc(${column}, 0.4) FROM t);
    SELECT count(*)${same} FROM t")" "240,true,true,true"
done

# FLOAT16: the byte order says the max is 1.1, so DuckDB skips the row group if min/max follow it
check "float16" "$("${DUCKDB}" -csv -noheader -c "
  SELECT count(*) FROM '${DIR}/float16.parquet' WHERE x = 5.0")" "1"

# Every type: DuckDB reads each column, with the null count the writer was given. It shows the
# bounds of types without a defined order, which pyarrow hides, so check here that there are none.
for set in types single; do
  nulls="$("${DUCKDB}" -csv -noheader -c "
    SELECT len(list_filter(COLUMNS(* EXCLUDE (id)), lambda x: x IS NULL))
    FROM read_json('${DIR}/${set}.json', maximum_object_size = 100000000)")"
  fives="$(grep '^"f16":' "${DIR}/${set}.json" | grep -o '"0045"' | wc -l | tr -d ' ')"
  zeros="$(grep '^"f16":' "${DIR}/${set}.json" | grep -o -E '"00(00|80)"' | wc -l | tr -d ' ')"
  for codec in uncompressed snappy lz4_raw zstd gzip; do
    for encoding in dict nodict; do
      f="${DIR}/${set}-${codec}-${encoding}.parquet"
      check "${set}-${codec}-${encoding} nulls" "$("${DUCKDB}" -csv -noheader -c "
        SELECT count_if(COLUMNS(* EXCLUDE (id)) IS NULL) FROM '${f}'")" "${nulls}"
      check "${set}-${codec}-${encoding} f16" "$("${DUCKDB}" -csv -noheader -c "
        SELECT (SELECT count(*) FROM '${f}' WHERE f16 = 5.0),
               (SELECT count(*) FROM '${f}' WHERE f16 = 0.0)")" "${fives},${zeros}"
      check "${set}-${codec}-${encoding} bounds" "$("${DUCKDB}" -csv -noheader -c "
        SELECT count(DISTINCT path_in_schema), count(stats_null_count) = count(*),
               count(stats_min), count(stats_max), count(stats_min_value), count(stats_max_value)
        FROM parquet_metadata('${f}')
        WHERE path_in_schema IN ('ts_flba12', 'interval', 'geom', 'geog')")" "4,true,0,0,0,0"
    done
  done
done

exit "${status}"
