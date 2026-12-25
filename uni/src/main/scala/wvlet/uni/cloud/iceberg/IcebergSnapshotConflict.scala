package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetException

/**
  * A write with [[wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions.withExpectedSnapshot]] found
  * another current snapshot in the table. Nothing was committed: read the table again and make the
  * rows from what it holds now
  *
  * @param expected
  *   the snapshot that the write expected; none for a table without one
  * @param current
  *   the table's snapshot; none for a table without one, or when the table is gone
  */
class IcebergSnapshotConflict(root: String, val expected: Option[Long], val current: Option[Long])
    extends ParquetException(
      s"This write to ${root} expects ${IcebergSnapshotConflict.describe(
          expected
        )}, but the table now has ${IcebergSnapshotConflict.describe(current)}"
    )

private object IcebergSnapshotConflict:
  private def describe(id: Option[Long]): String = id.fold("no snapshot")(i => s"snapshot ${i}")
