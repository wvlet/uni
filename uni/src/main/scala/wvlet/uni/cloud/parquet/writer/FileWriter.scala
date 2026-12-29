package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetWriteOptions
import wvlet.uni.cloud.parquet.SchemaElements
import wvlet.uni.cloud.parquet.codec.Compressors
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.io.codec.ByteBuf

import scala.collection.mutable
import scala.util.control.NonFatal

/**
  * Writes rows to a Parquet file: `PAR1`, the row groups, then the footer. One row group is
  * buffered in memory (as compressed pages) and written once it reaches the row group size, or the
  * number of rows that the options set.
  *
  * A row that does not fit the schema is rejected before anything is buffered, and the writer stays
  * usable. An I/O error closes the output without a footer, so the partial file never reads as a
  * valid Parquet file.
  *
  * `openOutput` is called after the schema and options are checked, so an invalid writer creates no
  * file.
  */
private[cloud] final class FileWriter(
    val schema: ParquetSchema,
    options: ParquetWriteOptions,
    openOutput: () => java.io.OutputStream,
    /** The sort order to record in each row group; the caller writes the rows in this order */
    sortingColumns: IndexedSeq[SortingColumn] = IndexedSeq.empty
) extends AutoCloseable:
  import FileWriter.*

  if schema.columns.isEmpty then
    throw IllegalArgumentException("A Parquet schema needs at least one column")

  Compressors.check(options.compression, options.compressionLevel)

  private val writers = schema.columns.map(ColumnWriter(_, options))
  // For the loops that visit every column for each row
  private val writerArray   = writers.toArray
  private lazy val shredder = Shredder(schema)
  private val output        = CountingOutput(openOutput())
  private val rowGroups     = mutable.ArrayBuffer.empty[RowGroupMeta]
  private val maxGroupRows  = options.rowGroupRows.getOrElse(Long.MaxValue)
  private var groupRows     = 0L
  private var totalRows     = 0L
  private var closed        = false
  private var failure       = Option.empty[Throwable]

  io(output.write(Magic))

  def numRows: Long = totalRows

  /** Writes a row given as MessagePack bytes; see [[Shredder]] */
  def write(row: Array[Byte]): Unit = write(row, row.length)

  /** Writes a row given as the MessagePack bytes `row[0, len)` */
  def write(row: Array[Byte], len: Int): Unit =
    ensureOpen()
    shredder.shred(row, len)
    commitRow()

  /** Writes a row given as Scala values; see [[Shredder.shredRecord]] */
  def writeRecord(record: Any): Unit =
    ensureOpen()
    shredder.shredRecord(record)
    commitRow()

  private def commitRow(): Unit = io {
    shredder.commit(writerArray)
    groupRows += 1
    totalRows += 1
    if groupRows >= maxGroupRows || bufferedSize >= options.rowGroupSize then
      flushRowGroup()
  }

  /**
    * Writes `numRows` rows column by column: `writeSlice(writers, from, to)` appends rows [from,
    * to) to every column writer, calling `endRow()` after each row. Rows are passed in slices sized
    * from the bytes per row seen so far, so a row group closes within a few rows of the row group
    * size, at a row boundary, and never has more than the row limit.
    */
  def writeColumns(numRows: Int)(writeSlice: (IndexedSeq[ColumnWriter], Int, Int) => Unit): Unit =
    ensureOpen()
    io {
      var from = 0
      while from < numRows do
        val to = from + sliceSize(numRows - from)
        writeSlice(writers, from, to)
        groupRows += to - from
        totalRows += to - from
        buffered = bufferedSize
        bytesPerRow = math.max(1.0, buffered.toDouble / groupRows)
        if groupRows >= maxGroupRows || buffered >= options.rowGroupSize then
          flushRowGroup()
          buffered = 0
        from = to
    }

  // Bytes buffered after the last slice, and the estimated bytes per row from the current or the
  // previous row group
  private var buffered    = 0L
  private var bytesPerRow = 0.0

  private def sliceSize(rows: Int): Int =
    val remaining = math.min(rows.toLong, maxGroupRows - groupRows)
    if bytesPerRow == 0.0 then
      math.min(remaining, 16L).toInt
    else
      val left = (options.rowGroupSize - buffered).toDouble / bytesPerRow
      math.max(1L, math.min(math.min(remaining, MaxSlice), left.toLong + 1)).toInt

  private[parquet] def bufferedSize: Long =
    var s = 0L
    var i = 0
    while i < writerArray.length do
      s += writerArray(i).bufferedSize
      i += 1
    s

  /** Bytes written to the output so far: the whole file once it is closed */
  private[cloud] def bytesWritten: Long = output.position

  /** The row groups written so far, with their column statistics */
  private[cloud] def rowGroupMetas: IndexedSeq[RowGroupMeta] = rowGroups.toIndexedSeq

  /** Whether [[close]] wrote the whole file */
  private[cloud] def isFinished: Boolean = finished

  /** The file size if it were closed now, not counting the footer */
  private[cloud] def estimatedSize: Long = output.position + bufferedSize

  /** True after an I/O error, which closed the output */
  private[parquet] def hasFailed: Boolean = failure.isDefined

  /**
    * Writes the buffered rows out as a row group now, before the row group size is reached, to free
    * memory. The file stays open.
    */
  private[parquet] def flushBuffered(): Unit =
    ensureOpen()
    if groupRows > 0 then
      io {
        flushRowGroup()
        buffered = 0
      }

  private var finished = false

  private def ensureOpen(): Unit =
    failure.foreach(e =>
      throw ParquetException(s"The Parquet writer failed earlier: ${e.getMessage}", e)
    )
    if closed then
      throw ParquetException("The Parquet writer is closed")

  private def io[A](body: => A): A =
    try
      body
    catch
      case NonFatal(e) =>
        failure = Some(e)
        closed = true
        try
          output.abort()
        catch
          case NonFatal(_) =>
        throw e

  private def flushRowGroup(): Unit =
    // Compress in parallel, then write the chunks in order
    wvlet
      .uni
      .cloud
      .parquet
      .WriteParallelism
      .run(writers.size, options.parallelism)(i => writers(i).finishPages())
    val chunks = writers.map(_.writeChunk(output))
    rowGroups +=
      RowGroupMeta(
        columns = chunks,
        totalByteSize = chunks.map(_.totalUncompressedSize).sum,
        numRows = groupRows,
        ordinal = Some(rowGroups.size),
        sortingColumns = sortingColumns
      )
    groupRows = 0

  /** Discards the file: an object store upload is aborted, so no partial file appears */
  def abort(): Unit =
    if !closed then
      closed = true
      output.abort()

  /** Writes the remaining rows and the footer, then closes the output */
  override def close(): Unit =
    if !closed then
      io {
        if groupRows > 0 then
          flushRowGroup()
        // The ordinal has 16 bits, and some readers want it in every row group or in none
        val groups =
          if rowGroups.size > Short.MaxValue + 1 then
            rowGroups.map(_.copy(ordinal = None)).toIndexedSeq
          else
            rowGroups.toIndexedSeq
        val footer = MetadataEncoder.fileMetaData(
          FileMetaData(
            version = 2,
            schema = SchemaElements.of(schema),
            numRows = totalRows,
            rowGroups = groups,
            keyValueMetadata = options.keyValueMetadata,
            createdBy = Some(CreatedBy)
          )
        )
        output.write(footer)
        val tail = ByteBuf(8)
        tail.writeIntLE(footer.length)
        tail.write(Magic)
        output.write(tail.toByteArray)
        output.flush()
        closed = true
        output.close()
        finished = true
      }

end FileWriter

private[cloud] object FileWriter:
  private val Magic     = "PAR1".getBytes("US-ASCII")
  private val CreatedBy = "uni"
  private val MaxSlice  = 4096L
