package wvlet.uni.cloud.parquet

import scala.collection.immutable.ArraySeq

/**
  * Options for reading a Parquet file.
  *
  * @param columns
  *   the columns to read, or None for all of them. A dotted name such as `address.city` reads one
  *   field of a struct and returns the struct with only the selected fields; a top-level column
  *   with that exact name wins.
  * @param binaryAsString
  *   decode BYTE_ARRAY columns without a logical type as UTF-8 strings, in case classes, row maps,
  *   JSON, and [[ColumnVector.getValue]]. Older writers (for example Hive and Impala) store strings
  *   without the STRING annotation.
  * @param rowGroupFilter
  *   skip row groups whose statistics show that no row matches. Rows of the row groups that are
  *   read are not filtered. Columns and literals the check doesn't understand are ignored.
  * @param maxMergeGap
  *   column chunks closer than this many bytes are fetched in one read, which saves round trips
  *   over HTTP
  * @param batchSize
  *   the most rows in one batch of [[ParquetFile.readBatches]], or None for whole row groups. A row
  *   group is also split when a column's values in it pass 1 GiB, so a batch stays below the 2 GiB
  *   limit of an array. With a [[filter]], batches can be smaller, since rows that don't match are
  *   removed.
  * @param filter
  *   return only the rows that match. Files and row groups that can't match are skipped as with
  *   [[rowGroupFilter]]. A filter that can't be evaluated exactly (an unknown or list column, an
  *   unsupported type such as DECIMAL, or a literal that can't be converted without loss) fails
  *   when the read starts.
  * @param int32DecimalAsLong
  *   read top-level DECIMAL columns stored as INT32 into [[ColumnVector.LongColumn]]s of unscaled
  *   values, widened while the decoded values are copied, for consumers that keep decimals as Long
  *   values
  * @param dictionaryCodesOnly
  *   top-level BYTE_ARRAY columns whose dictionary-encoded rows are read as dictionary entries
  *   only, without copying each row's bytes: [[ColumnVector.BinaryColumn.dictionaryIndex]] and the
  *   accessors ([[ColumnVector.BinaryColumn.getString]], `getBytes`, `length`, `getValue`) read the
  *   entry, while the raw `offsets` and `data` hold an empty value for such rows. For consumers
  *   that group or compare by entry and need each distinct value once. Columns a [[filter]] reads
  *   are read as usual.
  * @param verifyChecksums
  *   check the CRC of every page that is read and carries one, and fail with a [[ParquetException]]
  *   that names the column when it doesn't match the page's bytes. Pages without a CRC are
  *   accepted, and pages that are skipped are not checked. Off by default, since it costs decode
  *   time.
  * @param maxDecodedBytes
  *   the most bytes one column may hold decoded while a batch is read: its levels, its values, and
  *   the scratch arrays of the page being decoded. A page that would pass it fails with a
  *   [[ParquetException]] before anything is allocated. Valid encodings such as RLE can expand a
  *   few bytes into billions of values, so this keeps a crafted file from exhausting memory. The
  *   default, 2 GiB, is above what a batch of a real file holds, since batches end near 1 GiB.
  * @param rowPositions
  *   return only the rows at these positions in the file, counted from 0 over all row groups, or
  *   None for all rows. Rows come in the file's order, each once, whatever the order of the
  *   positions and however often one is repeated; no positions give no rows. A position that isn't
  *   a row of the file fails with an IllegalArgumentException when the read starts. With a
  *   [[filter]], a row must also match it. Row groups and pages without a wanted row are not
  *   decoded, except in list and map columns, and string columns that may decode to more than 1 GiB
  *   or are encoded as DELTA_BYTE_ARRAY. For one [[ParquetFile]]: a [[ParquetDataset]] refuses it.
  */
case class ParquetReadOptions(
    columns: Option[Seq[String]] = None,
    binaryAsString: Boolean = false,
    rowGroupFilter: Option[ParquetFilter] = None,
    maxMergeGap: Int = 1024 * 1024,
    batchSize: Option[Int] = None,
    filter: Option[ParquetFilter] = None,
    int32DecimalAsLong: Boolean = false,
    dictionaryCodesOnly: Set[String] = Set.empty,
    verifyChecksums: Boolean = false,
    maxDecodedBytes: Long = ParquetReadOptions.DefaultMaxDecodedBytes,
    rowPositions: Option[IndexedSeq[Long]] = None
):
  def withColumns(names: String*): ParquetReadOptions          = copy(columns = Some(names))
  def noColumns(): ParquetReadOptions                          = copy(columns = None)
  def withBinaryAsString(enabled: Boolean): ParquetReadOptions = copy(binaryAsString = enabled)
  def withFilter(f: ParquetFilter): ParquetReadOptions         = copy(filter = Some(f))
  def noFilter(): ParquetReadOptions                           = copy(filter = None)
  def withRowGroupFilter(f: ParquetFilter): ParquetReadOptions = copy(rowGroupFilter = Some(f))
  def noRowGroupFilter(): ParquetReadOptions                   = copy(rowGroupFilter = None)
  def withMaxMergeGap(bytes: Int): ParquetReadOptions          = copy(maxMergeGap = bytes)

  /**
    * Read top-level DECIMAL columns stored as INT32 into LongColumns (unscaled values), so that a
    * consumer keeping decimals as Long values doesn't widen them in another pass
    */
  def withInt32DecimalAsLong(enabled: Boolean): ParquetReadOptions = copy(int32DecimalAsLong =
    enabled
  )

  /** Read these columns' dictionary-encoded rows as dictionary entries only (see the class doc) */
  def withDictionaryCodesOnly(columns: String*): ParquetReadOptions = copy(dictionaryCodesOnly =
    columns.toSet
  )

  def noDictionaryCodesOnly(): ParquetReadOptions = copy(dictionaryCodesOnly = Set.empty)

  /** Check the CRC of every page read that carries one (see the class doc) */
  def withVerifyChecksums(enabled: Boolean): ParquetReadOptions = copy(verifyChecksums = enabled)

  /** The most decoded bytes one column may hold while a batch is read (see the class doc) */
  def withMaxDecodedBytes(bytes: Long): ParquetReadOptions =
    require(bytes > 0, s"maxDecodedBytes must be positive: ${bytes}")
    copy(maxDecodedBytes = bytes)

  def withBatchSize(rows: Int): ParquetReadOptions =
    require(rows > 0, s"batch size must be positive: ${rows}")
    copy(batchSize = Some(rows))

  def noBatchSize(): ParquetReadOptions = copy(batchSize = None)

  /** Return only the rows at these positions in the file (see the class doc) */
  def withRowPositions(positions: IterableOnce[Long]): ParquetReadOptions = copy(rowPositions =
    Some(ArraySeq.from(positions))
  )

  def noRowPositions(): ParquetReadOptions = copy(rowPositions = None)

  /** Both filters, for skipping files and row groups */
  private[parquet] def pruneFilter: Option[ParquetFilter] = ParquetFilter.both(
    rowGroupFilter,
    filter
  )

end ParquetReadOptions

object ParquetReadOptions:
  final val DefaultMaxDecodedBytes: Long = 2L << 30

  val default: ParquetReadOptions = ParquetReadOptions()
