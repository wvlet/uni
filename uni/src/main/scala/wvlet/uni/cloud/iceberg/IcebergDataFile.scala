package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.ParquetBatchWriter
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.format.RowGroupMeta

/**
  * A Parquet file for an [[IcebergFileCommit]] to add to a table. It holds only numbers, strings,
  * and bytes, so the process that wrote the file can send it to the one that commits.
  *
  * @param path
  *   the file's path relative to the table's root, with `/` separators, such as
  *   `data/part-0.parquet`
  * @param splitOffsets
  *   where each row group starts
  * @param columns
  *   the metrics of every column outside lists and maps
  */
case class IcebergDataFile(
    path: String,
    numRows: Long,
    sizeInBytes: Long,
    splitOffsets: Seq[Long],
    columns: Seq[IcebergColumnMetrics]
)

object IcebergDataFile:
  /**
    * Describes the file that `writer` wrote at `path`, relative to the table's root. The writer
    * must be closed, and have written with [[IcebergFileCommit.schema]]
    */
  def of(path: String, writer: ParquetBatchWriter): IcebergDataFile =
    if !writer.isFinished then
      throw IllegalStateException(s"Close the writer of ${path} before describing its file")
    writer
      .schema
      .columns
      .find(_.fieldId.isEmpty)
      .foreach { c =>
        throw ParquetException(
          s"Column ${c
              .pathString} of ${path} has no field ID. Write the file with IcebergFileCommit.schema"
        )
      }
    IcebergDataFile(
      path,
      writer.numRows,
      writer.bytesWritten,
      splitOffsetsOf(writer.rowGroupMetas),
      IcebergColumnMetrics.of(writer.schema, writer.rowGroupMetas)
    )

  private[cloud] def splitOffsetsOf(rowGroups: IndexedSeq[RowGroupMeta]): Seq[Long] =
    rowGroups.flatMap(_.columns.headOption.map(_.startOffset)).sorted

end IcebergDataFile

/**
  * What a manifest records about a column of a data file.
  *
  * @param compressedSize
  *   the column's bytes in the file
  * @param numValues
  *   the number of values, nulls included
  * @param numNulls
  *   the number of nulls, when the file's statistics have it
  * @param lower
  *   the smallest value in Iceberg's single-value binary form, for types that have one here
  * @param upper
  *   the largest value, as `lower`
  */
case class IcebergColumnMetrics(
    fieldId: Int,
    compressedSize: Long,
    numValues: Long,
    numNulls: Option[Long],
    lower: Option[Array[Byte]],
    upper: Option[Array[Byte]]
)

object IcebergColumnMetrics:
  /** The metrics of each leaf column with a field ID, from the row groups' statistics */
  private[cloud] def of(
      schema: ParquetSchema,
      rowGroups: IndexedSeq[RowGroupMeta]
  ): Seq[IcebergColumnMetrics] =
    for
      c  <- schema.columns.filter(_.maxRepetitionLevel == 0)
      id <- c.fieldId
      chunks = rowGroups.flatMap(_.columns.lift(c.columnIndex))
      if chunks.size == rowGroups.size
    yield
      val stats = chunks.flatMap(_.statistics)
      // Row groups with only nulls have no min or max
      val ranges     = stats.filterNot(_.isLegacyMinMax).flatMap(s => s.min.zip(s.max))
      val withValues = chunks.count(ch =>
        ch.statistics.forall(s => !s.nullCount.contains(ch.numValues))
      )
      val order = IcebergWrite
        .boundOrder(c)
        .filter(_ => ranges.nonEmpty && ranges.size == withValues)
      IcebergColumnMetrics(
        id,
        chunks.map(_.totalCompressedSize).sum,
        chunks.map(_.numValues).sum,
        Option.when(stats.size == chunks.size && stats.forall(_.nullCount.isDefined))(
          stats.map(_.nullCount.get).sum
        ),
        order.map(cmp =>
          ranges
            .map(_._1)
            .reduce((a, b) =>
              if cmp(a, b) <= 0 then
                a
              else
                b
            )
        ),
        order.map(cmp =>
          ranges
            .map(_._2)
            .reduce((a, b) =>
              if cmp(a, b) >= 0 then
                a
              else
                b
            )
        )
      )

end IcebergColumnMetrics
