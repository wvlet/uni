"""Delta tables with deletion vectors, written by delta-spark, and Spark's rows at every version.

  uv run --with pyspark==4.3.0 --with delta-spark==4.5.0 python make_delta_dv.py <out-dir> [all]

`dv/` is the CI fixture (without its .crc files), and `dv_expected.jsonl` Spark's rows. With `all`, the other tables are larger, for comparing Uni with Spark by hand.
Each table has `<name>_expected.jsonl`: one line per version, with its rows sorted by id.
"""
import json, os, sys
from delta import configure_spark_with_delta_pip
from pyspark.sql import SparkSession

out = os.path.abspath(sys.argv[1])
os.makedirs(out, exist_ok=False)
spark = configure_spark_with_delta_pip(
    SparkSession.builder.master("local[2]")
    .config("spark.sql.extensions", "io.delta.sql.DeltaSparkSessionExtension")
    .config("spark.sql.catalog.spark_catalog", "org.apache.spark.sql.delta.catalog.DeltaCatalog")
    .config("spark.sql.shuffle.partitions", "2")
    .config("spark.ui.enabled", "false")
    .config("spark.sql.warehouse.dir", out + "/_warehouse")
).getOrCreate()
spark.sparkContext.setLogLevel("ERROR")
sql = spark.sql

def create(name, partitioned=True, props=""):
    p = f"{out}/{name}"
    part = "PARTITIONED BY (country)" if partitioned else ""
    sql(f"CREATE TABLE delta.`{p}` (id BIGINT, name STRING, country STRING) USING delta {part} "
        f"TBLPROPERTIES ('delta.enableDeletionVectors'='true'{props})")
    return p

def insert(p, lo, hi, files=1):
    spark.range(lo, hi, 1, files).selectExpr(
        "id", "concat('n', id) AS name", "CASE WHEN id % 2 = 0 THEN 'JP' ELSE 'US' END AS country"
    ).write.format("delta").mode("append").save(p)

def expected(name):
    p = f"{out}/{name}"
    versions = [r[0] for r in sql(f"DESCRIBE HISTORY delta.`{p}`").select("version").collect()]
    with open(f"{out}/{name}_expected.jsonl", "w") as f:
        for v in sorted(versions):
            rows = [r.asDict() for r in spark.read.format("delta").option("versionAsOf", v).load(p).orderBy("id", "name").collect()]
            f.write(json.dumps({"version": v, "rows": rows}, separators=(",", ":")) + "\n")
            print(name, v, len(rows))

# The CI fixture: two files share a DV file, a DV replaced by a larger one, a checkpoint, an update
p = create("dv", props=",'delta.checkpointInterval'='4'")
insert(p, 0, 40)
sql(f"DELETE FROM delta.`{p}` WHERE id IN (0, 1, 7, 8)")
sql(f"DELETE FROM delta.`{p}` WHERE id BETWEEN 20 AND 29 AND country = 'US'")
sql(f"UPDATE delta.`{p}` SET name = 'updated' WHERE id = 10")
sql(f"DELETE FROM delta.`{p}` WHERE id = 38")
expected("dv")

if len(sys.argv) > 2 and sys.argv[2] == "all":
    # Many row groups, array/bitmap/run containers, positions past 65536
    spark.sparkContext._jsc.hadoopConfiguration().set("parquet.block.size", str(256 * 1024))
    spark.sparkContext._jsc.hadoopConfiguration().set("parquet.block.size.row.check.min", "100")
    p = create("big", partitioned=False)
    insert(p, 0, 200000)
    sql(f"DELETE FROM delta.`{p}` WHERE id % 1000 = 3")
    sql(f"DELETE FROM delta.`{p}` WHERE id BETWEEN 60000 AND 72000")
    sql(f"DELETE FROM delta.`{p}` WHERE id > 100000 AND id % 3 = 0")
    expected("big")

    p = create("merge")
    insert(p, 0, 100, 3)
    sql(f"""MERGE INTO delta.`{p}` t USING (SELECT id, 'merged' AS name, CASE WHEN id % 2 = 0 THEN 'JP' ELSE 'US' END AS country FROM range(90, 120)) s
            ON t.id = s.id WHEN MATCHED AND s.id % 5 = 0 THEN DELETE WHEN MATCHED THEN UPDATE SET * WHEN NOT MATCHED THEN INSERT *""")
    sql(f"DELETE FROM delta.`{p}` WHERE country = 'JP' AND id < 50")
    sql(f"OPTIMIZE delta.`{p}`")
    sql(f"DELETE FROM delta.`{p}` WHERE id % 7 = 0")
    expected("merge")

    # A shallow clone names data files and deletion vectors by absolute URI
    sql(f"CREATE TABLE delta.`{out}/clone` SHALLOW CLONE delta.`{p}`")
    sql(f"DELETE FROM delta.`{out}/clone` WHERE id = 1")
    expected("clone")
spark.stop()
