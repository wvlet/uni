# Writes the `v2_json` and `v2_parquet` fixtures, Delta tables whose log starts at a v2 checkpoint
# with sidecar files, with Delta on Spark. Needs JDK 17 or 21 (JAVA_HOME):
#   uv run --no-project --with pyspark==4.0.1 --with delta-spark==4.0.0 python make_delta_v2_checkpoint.py <out>
# v2_expected.jsonl holds the rows Spark reads, for either table.
import glob, json, os, sys
from delta import configure_spark_with_delta_pip
from pyspark.sql import SparkSession

out = os.path.abspath(sys.argv[1])
os.makedirs(out, exist_ok=True)
spark = configure_spark_with_delta_pip(
    SparkSession.builder.master("local[1]")
    .config("spark.sql.extensions", "io.delta.sql.DeltaSparkSessionExtension")
    .config("spark.sql.catalog.spark_catalog", "org.apache.spark.sql.delta.catalog.DeltaCatalog")
    .config("spark.sql.shuffle.partitions", "1")
    .config("spark.databricks.delta.checkpoint.partSize", "2")
    .config("spark.ui.enabled", "false")
).getOrCreate()
spark.sparkContext.setLogLevel("ERROR")

rows = {}
for format in ["json", "parquet"]:
    path = os.path.join(out, f"v2_{format}")
    t = f"delta.`{path}`"
    spark.conf.set("spark.databricks.delta.checkpointV2.topLevelFileFormat", format)
    spark.sql(f"""CREATE TABLE {t} (id BIGINT, name STRING) USING delta TBLPROPERTIES (
        'delta.checkpointPolicy' = 'v2', 'delta.checkpointInterval' = '5', 'delta.enableDeletionVectors' = 'false')""")
    for i in range(4):
        spark.sql(f"INSERT INTO {t} VALUES ({i}, 'n{i}')")
    # Version 5 has the checkpoint, with the removed file as a tombstone
    spark.sql(f"DELETE FROM {t} WHERE id = 1")
    spark.sql(f"INSERT INTO {t} VALUES (4, 'n4')")
    rows[format] = sorted(spark.read.format("delta").load(path).toJSON().collect())
    log = os.path.join(path, "_delta_log")
    for v in range(5):
        os.remove(f"{log}/{v:020d}.json")

assert rows["json"] == rows["parquet"]
with open(os.path.join(out, "v2_expected.jsonl"), "w") as f:
    f.writelines(r + "\n" for r in rows["json"])
for crc in glob.glob(f"{out}/v2_*/**/.*.crc", recursive=True) + glob.glob(f"{out}/v2_*/**/*.crc", recursive=True):
    if os.path.exists(crc):
        os.remove(crc)
