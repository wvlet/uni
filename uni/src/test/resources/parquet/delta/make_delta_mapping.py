# Writes the `mapped_name` and `mapped_id` fixtures, Delta tables with column mapping, with Delta on
# Spark (delta-rs writes none). Needs JDK 17 or 21 (JAVA_HOME):
#   uv run --no-project --with pyspark==4.0.1 --with delta-spark==4.0.0 python make_delta_mapping.py <out>
# mapped_expected.jsonl holds the rows Spark reads, for either table.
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
    .config("spark.sql.session.timeZone", "UTC")
    .config("spark.ui.enabled", "false")
).getOrCreate()
spark.sparkContext.setLogLevel("ERROR")

rows = {}
for mode in ["name", "id"]:
    path = os.path.join(out, f"mapped_{mode}")
    t = f"delta.`{path}`"
    spark.sql(f"""CREATE TABLE {t} (id BIGINT, old STRING, gone INT, s STRUCT<x: INT, y: STRING>,
        items ARRAY<STRUCT<k: INT>>, attrs MAP<STRING, STRUCT<v: INT>>, p STRING)
        USING delta PARTITIONED BY (p)
        TBLPROPERTIES ('delta.columnMapping.mode' = '{mode}', 'delta.enableDeletionVectors' = 'false')""")
    spark.sql(f"""INSERT INTO {t} VALUES
        (1, 'a', 10, struct(1, 'sa'), array(struct(1)), map('m', struct(1)), 'p1'),
        (2, 'b', 20, NULL, NULL, NULL, 'p1')""")
    # `old` swaps its name with a new column, and `gone` comes back as another column
    spark.sql(f"ALTER TABLE {t} RENAME COLUMN old TO name")
    spark.sql(f"ALTER TABLE {t} RENAME COLUMN s.x TO z")
    spark.sql(f"ALTER TABLE {t} RENAME COLUMN items.element.k TO k2")
    spark.sql(f"ALTER TABLE {t} RENAME COLUMN attrs.value.v TO v2")
    spark.sql(f"ALTER TABLE {t} RENAME COLUMN p TO part")
    spark.sql(f"ALTER TABLE {t} DROP COLUMN gone")
    spark.sql(f"ALTER TABLE {t} DROP COLUMN s.y")
    spark.sql(f"ALTER TABLE {t} ADD COLUMNS (gone STRING, old INT, s.x STRING)")
    spark.sql(f"""INSERT INTO {t} (id, name, s, items, attrs, part, gone, old) VALUES
        (3, 'c', struct(3, 'sx'), array(struct(3)), map('m', struct(3)), 'p2', 'back', 30)""")
    rows[mode] = sorted(spark.read.format("delta").load(path).toJSON().collect())

assert rows["name"] == rows["id"]
with open(os.path.join(out, "mapped_expected.jsonl"), "w") as f:
    f.writelines(r + "\n" for r in rows["name"])
for crc in glob.glob(f"{out}/mapped_*/**/.*.crc", recursive=True) + glob.glob(f"{out}/mapped_*/_delta_log/*.crc"):
    os.remove(crc)
