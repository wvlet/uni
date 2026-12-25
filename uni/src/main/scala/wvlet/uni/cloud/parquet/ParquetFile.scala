package wvlet.uni.cloud.parquet

import wvlet.uni.io.codec.Bytes
import wvlet.uni.json.JSON.JSONObject
import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.cloud.parquet.column.Assembly
import wvlet.uni.cloud.parquet.column.ChunkInput
import wvlet.uni.cloud.parquet.column.ColumnChunkCursor
import wvlet.uni.cloud.parquet.column.FetchBuffers
import wvlet.uni.cloud.parquet.column.FilterStep
import wvlet.uni.cloud.parquet.column.FilteredBatches
import wvlet.uni.cloud.parquet.column.RowChoice
import wvlet.uni.cloud.parquet.column.RowGroupBatches
import wvlet.uni.cloud.parquet.column.SelectiveCursor
import wvlet.uni.cloud.parquet.column.ValueBuffer
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.cloud.parquet.io.ByteReader
import wvlet.uni.cloud.parquet.thrift.CompactProtocol
import wvlet.uni.rx.Rx
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.WeaverContext

/**
  * An open Parquet file. The footer (schema and row group metadata) is read when the file is
  * opened; column data is read one row group at a time.
  *
  * Synchronous methods need a [[ByteSource]] (JVM, Scala Native, and Node.js). The `...Async`
  * methods work with any [[AsyncByteSource]], including HTTP in browsers.
  */
class ParquetFile private[parquet] (
    val source: AsyncByteSource,
    val metadata: FileMetaData,
    // The file's size when it is known, from opening it or from a dataset's listing or table
    // metadata, else -1. Column chunks past it are corrupt.
    fileSize: Long = -1L
) extends AutoCloseable:

  val schema: ParquetSchema = ParquetSchema.fromElements(metadata.schema)

  def numRows: Long                         = metadata.numRows
  def rowGroups: IndexedSeq[RowGroupMeta]   = metadata.rowGroups
  def numRowGroups: Int                     = metadata.rowGroups.size
  def keyValueMetadata: Map[String, String] = metadata.keyValueMetadata
  def createdBy: Option[String]             = metadata.createdBy

  override def close(): Unit = source.close()

  private def syncSource: ByteSource =
    source match
      case s: ByteSource =>
        s
      case _ =>
        throw UnsupportedOperationException(
          s"${source.name} can only be read asynchronously. Use the ...Async methods."
        )

  // ---- Synchronous reading ----

  /**
    * Reads one row group into column vectors, as one batch. A row group with more than 2 GiB of
    * values in a column does not fit in one batch and fails; [[readBatches]] reads it in several.
    * The batch size option does not apply here.
    */
  def readRowGroup(
      index: Int,
      options: ParquetReadOptions = ParquetReadOptions.default
  ): ColumnBatch =
    val sel    = selection(options)
    val opts   = withFilterColumns(options)
    val choice = rowChoice(index, sel)
    val plan   = planRowGroup(index, opts, pagesToSkip(index, sel, choice))
    wholeRowGroup(index, fetchedBatches(plan, opts, whole = true, sel, choice))

  /**
    * Indices of the row groups to read: all of them, minus those the row group filter skips and
    * those without a wanted row position
    */
  def selectRowGroups(options: ParquetReadOptions = ParquetReadOptions.default): IndexedSeq[Int] =
    val groups =
      options.pruneFilter match
        case None =>
          0 until numRowGroups
        case Some(f) =>
          (0 until numRowGroups).filter(i =>
            ParquetFilter.mayMatch(f, schema, rowGroups(i), options.binaryAsString)
          )
    if options.rowPositions.isEmpty then
      groups
    else
      val wanted = selection(options).positions.get
      groups.filter(i =>
        RowChoice.firstAtLeast(wanted, rowStarts(i)) <
          RowChoice.firstAtLeast(wanted, rowStarts(i + 1))
      )

  /**
    * Reads the selected row groups in order, one batch per row group. A row group is split into
    * several batches when [[ParquetReadOptions.withBatchSize]] asks for fewer rows, or when a
    * column's values in it pass 1 GiB.
    */
  def readBatches(options: ParquetReadOptions = ParquetReadOptions.default): Iterator[ColumnBatch] =
    selectRowGroups(options).iterator.flatMap(i => rowGroupBatches(i, options))

  /** Reads every row into `A` through Weaver. Columns are matched to fields by name. */
  def readAs[A](options: ParquetReadOptions = ParquetReadOptions.default)(using
      weaver: Weaver[A]
  ): Iterator[A] = readBatches(options).flatMap(b => ParquetFile.rows(b, weaver, options))

  /**
    * Reads every row as a map from column name to value, in schema column order. Values are those
    * of [[ColumnVector.getValue]]: logical types applied (for example Instant, LocalDate,
    * BigDecimal), lists as Seq, maps as Map, and groups as Map[String, Any].
    */
  def readRows(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Iterator[Map[String, Any]] = readBatches(options).flatMap(_.rows)

  /** Reads every row as a JSON object. See [[ParquetJson]] for how values map to JSON. */
  def readJson(options: ParquetReadOptions = ParquetReadOptions.default): Iterator[JSONObject] =
    readRows(options).map(ParquetJson.fromRow)

  /**
    * Statistics of each leaf column, keyed by its dotted path, summed over every row group. They
    * come from the footer, so no column data is read.
    */
  lazy val columnStatistics: Map[String, ColumnStatistics] = ColumnStatistics.of(schema, rowGroups)

  // ---- Asynchronous reading ----

  /** Reads one row group as one batch, as [[readRowGroup]] does */
  def readRowGroupAsync(
      index: Int,
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[ColumnBatch] = Rx
    .single {
      val sel = selection(options)
      (sel, withFilterColumns(options))
    }
    .flatMap { (sel, opts) =>
      val plan = planRowGroup(index, opts)
      fetchAsync(plan).map(in =>
        wholeRowGroup(index, batches(plan, in, opts, whole = true, sel, rowChoice(index, sel)))
      )
    }

  /** The position in the file of a row group's first row */
  private[parquet] def firstRow(index: Int): Long = rowStarts(index)

  private lazy val rowStarts: Array[Long] = rowGroups.map(_.numRows).scanLeft(0L)(_ + _).toArray

  /**
    * The batches of one row group, as [[readBatches]] splits them, without the rows whose positions
    * in the file are in `deleted` (sorted)
    */
  private[parquet] def rowGroupBatches(
      index: Int,
      options: ParquetReadOptions,
      deleted: Array[Long] = Array.emptyLongArray
  ): Iterator[ColumnBatch] =
    val sel    = selection(options)
    val opts   = withFilterColumns(options)
    val choice = rowChoice(index, sel, deleted)
    val plan   = planRowGroup(index, opts, pagesToSkip(index, sel, choice))
    nonEmpty(fetchedBatches(plan, opts, whole = false, sel, choice), sel)

  /** The batches of one row group, as [[rowGroupBatches]] gives them */
  private[parquet] def rowGroupBatchesAsync(
      index: Int,
      options: ParquetReadOptions,
      deleted: Array[Long] = Array.emptyLongArray
  ): Rx[Iterator[ColumnBatch]] = Rx
    .single {
      val sel = selection(options)
      (sel, withFilterColumns(options))
    }
    .flatMap { (sel, opts) =>
      val plan = planRowGroup(index, opts)
      fetchAsync(plan).map(in =>
        nonEmpty(batches(plan, in, opts, whole = false, sel, rowChoice(index, sel, deleted)), sel)
      )
    }

  /**
    * Emits the batches of the selected row groups in order, as [[readBatches]] does. Unlike
    * [[readBatches]], a row group's batches are all decoded before the first is emitted.
    */
  def readBatchesAsync(options: ParquetReadOptions = ParquetReadOptions.default): Rx[ColumnBatch] =
    checked(options)(
      Rx.concatRx(
        selectRowGroups(options).map(i =>
          rowGroupBatchesAsync(i, options).flatMap(it => Rx.fromSeq(it.toSeq))
        )
      )
    )

  /** Emits every row decoded into `A` */
  def readAsAsync[A](
      options: ParquetReadOptions = ParquetReadOptions.default
  )(using weaver: Weaver[A]): Rx[A] = readBatchesAsync(options).flatMap(b =>
    Rx.fromSeq(ParquetFile.rows(b, weaver, options).toSeq)
  )

  /** Emits every row as a map from column name to value, as [[readRows]] does */
  def readRowsAsync(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[Map[String, Any]] = readBatchesAsync(options).flatMap(b => Rx.fromSeq(b.rows.toSeq))

  /** All rows as maps from column name to value, collected into one Seq */
  def readAllRowsAsync(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[Seq[Map[String, Any]]] =
    checked(options)(
      ParquetFile
        .sequence(selectRowGroups(options).map(rowGroupBatchesAsync(_, options)))
        .map(_.flatMap(_.flatMap(_.rows)))
    )

  /** Emits every row as a JSON object, as [[readJson]] does */
  def readJsonAsync(options: ParquetReadOptions = ParquetReadOptions.default): Rx[JSONObject] =
    readRowsAsync(options).map(ParquetJson.fromRow)

  /** All rows decoded into `A`, collected into one Seq */
  def readAllAsync[A](
      options: ParquetReadOptions = ParquetReadOptions.default
  )(using weaver: Weaver[A]): Rx[Seq[A]] =
    checked(options)(
      ParquetFile
        .sequence(selectRowGroups(options).map(rowGroupBatchesAsync(_, options)))
        .map(_.flatMap(_.flatMap(b => ParquetFile.rows(b, weaver, options))))
    )

  // ---- Row selection ----

  /** The rows of a read: its filter, and the positions it wants (sorted and distinct) */
  private case class Selection(filter: Option[Filtering], positions: Option[Array[Long]]):
    def isAll: Boolean = filter.isEmpty && positions.isEmpty

  /**
    * A row filter and the columns to return, or None for all of them. Columns the filter needs but
    * the read doesn't select are read too, then dropped.
    *
    * `steps` split the filter for filter-first decoding: each step names the top-level columns it
    * adds to those of the steps before it, and tests the conjuncts of the filter that need no other
    * columns.
    */
  private case class Filtering(
      rowFilter: ParquetFilter.RowFilter,
      extra: Seq[String],
      output: Option[IndexedSeq[ParquetField]],
      steps: IndexedSeq[(Seq[String], ParquetFilter.RowFilter)]
  ):
    def apply(b: ColumnBatch): ColumnBatch =
      val kept = rowFilter(b)
      output match
        case Some(fields) =>
          val byName = kept.columns.map(c => c.name -> c).toMap
          ColumnBatch(kept.numRows, fields.map(f => ColumnSelection.prune(byName(f.name), f)))
        case None =>
          kept

  // The last options a selection was made for: a read passes the same ones for each row group
  @volatile
  private var compiled: (ParquetReadOptions, Selection) = (null, Selection(None, None))

  /**
    * The rows of a read. Fails when the filter can't be evaluated exactly, or a position isn't a
    * row of the file.
    */
  private def selection(options: ParquetReadOptions): Selection =
    val (last, sel) = compiled
    if last eq options then
      sel
    else
      val s = Selection(compileFilter(options), options.rowPositions.map(sortedPositions))
      compiled = (options, s)
      s

  private def sortedPositions(positions: IndexedSeq[Long]): Array[Long] =
    val sorted = positions.toArray
    java.util.Arrays.sort(sorted)
    val rows = rowStarts(numRowGroups)
    if sorted.nonEmpty && (sorted.head < 0 || sorted.last >= rows) then
      val bad =
        if sorted.head < 0 then
          sorted.head
        else
          sorted.last
      throw IllegalArgumentException(
        s"Row position ${bad} is not in ${source.name}, which has ${rows} rows"
      )
    var n = 0
    sorted.foreach { p =>
      if n == 0 || sorted(n - 1) != p then
        sorted(n) = p
        n += 1
    }
    java.util.Arrays.copyOf(sorted, n)

  private def rowChoice(
      index: Int,
      sel: Selection,
      deleted: Array[Long] = Array.emptyLongArray
  ): RowChoice =
    checkIndex(index)
    RowChoice(deleted, sel.positions, firstRow(index))

  private def checkIndex(index: Int): Unit =
    if index < 0 || index >= numRowGroups then
      throw IndexOutOfBoundsException(
        s"Row group ${index} is out of range (0 until ${numRowGroups})"
      )

  /**
    * Whether a read likely skips pages of a column of a row group, so that it pays to read the
    * chunk page by page: the wanted positions leave few rows, or a filter that needs other columns
    * runs first and the column's rows are long lists.
    */
  private def pagesToSkip(
      index: Int,
      sel: Selection,
      choice: RowChoice
  ): (ParquetField.Primitive, ColumnChunkMeta) => Boolean =
    val rows = rowGroups(index).numRows
    if rows <= 0 || rows > ValueBuffer.MaxArrayLength then
      noPagesToSkip
    else if choice.wanted.isDefined then
      val selected            = choice.select(0, rows.toInt)
      def skipsMost(gap: Int) =
        selected != null &&
          FilteredBatches.rowsInGaps(selected, selected.length, rows.toInt, gap) > rows / 2
      lazy val flat = skipsMost(FilteredBatches.PageGap)
      (p, meta) =>
        val gap = pageGap(p, meta, rows)
        if gap == FilteredBatches.PageGap then
          flat
        else
          skipsMost(gap)
    else
      sel.filter match
        case Some(f) if lateMaterialization =>
          val names = f.steps.flatMap(_._1).toSet
          (p, meta) =>
            !names.contains(p.path.head) && pageGap(p, meta, rows) < FilteredBatches.PageGap
        case _ =>
          noPagesToSkip

  private val noPagesToSkip: (ParquetField.Primitive, ColumnChunkMeta) => Boolean = (_, _) => false

  /**
    * A gap of this many rows between selected ones may hold whole pages: for a list column, about
    * the rows of a page of 1 MiB
    */
  private def pageGap(p: ParquetField.Primitive, meta: ColumnChunkMeta, rows: Long): Int =
    if p.maxRepetitionLevel == 0 then
      FilteredBatches.PageGap
    else
      val perPage = rows.toDouble * (1 << 20) / math.max(1L, meta.totalUncompressedSize)
      math.max(1.0, math.min(FilteredBatches.PageGap.toDouble, perPage)).toInt

  private def compileFilter(options: ParquetReadOptions): Option[Filtering] = options
    .filter
    .map { f =>
      val rf     = ParquetFilter.RowFilter(f, schema, options.binaryAsString)
      val output = options.columns.map(_ => selectedFields(options))
      val extra  =
        output.fold(Seq.empty[String])(fs => rf.topColumns.filterNot(n => fs.exists(_.name == n)))
      Filtering(rf, extra, output, filterSteps(f, options.binaryAsString))
    }

  /**
    * The steps of a filter: its top-level AND conjuncts in order, a conjunct joining the step
    * before it when that step's columns already cover it
    */
  private def filterSteps(
      f: ParquetFilter,
      binaryAsString: Boolean
  ): IndexedSeq[(Seq[String], ParquetFilter.RowFilter)] =
    val steps   = IndexedSeq.newBuilder[(Seq[String], Seq[ParquetFilter])]
    var current = Option.empty[(Seq[String], Seq[ParquetFilter])]
    var decoded = Set.empty[String]
    ParquetFilter
      .conjuncts(f)
      .foreach { c =>
        val cols  = ParquetFilter.RowFilter(c, schema, binaryAsString).topColumns
        val added = cols.filterNot(decoded.contains)
        current match
          case Some((names, cs)) if added.isEmpty =>
            current = Some((names, cs :+ c))
          case _ =>
            current.foreach(steps += _)
            current = Some((added, Vector(c)))
        decoded ++= added
      }
    current.foreach(steps += _)
    steps
      .result()
      .map { (names, cs) =>
        names -> ParquetFilter.RowFilter(ParquetFilter.conjunction(cs).get, schema, binaryAsString)
      }

  end filterSteps

  private def withFilterColumns(options: ParquetReadOptions): ParquetReadOptions =
    // The filter's own names, so a filter on one field of a struct doesn't read the others
    options.filter match
      case Some(f) =>
        options.copy(columns =
          options
            .columns
            .map(cs =>
              cs ++
                f.columnNames
                  .map(ColumnSelection.filterColumn(schema, _))
                  .distinct
                  .filterNot(cs.contains)
            )
        )
      case None =>
        options

  /** Drops the batches a selection left without rows */
  private def nonEmpty(it: Iterator[ColumnBatch], sel: Selection): Iterator[ColumnBatch] =
    if sel.isAll then
      it
    else
      it.filter(_.numRows > 0)

  /** Checks the selection when the stream starts, even when no row group is selected */
  private def checked[A](options: ParquetReadOptions)(body: => Rx[A]): Rx[A] =
    if options.filter.isEmpty && options.rowPositions.isEmpty then
      body
    else
      Rx.single(selection(options)).flatMap(_ => body)

  // ---- Planning and decoding ----

  private[parquet] case class FetchRange(offset: Long, length: Int)

  /**
    * A column chunk to read. With a window size, it is read in windows of at least that size
    * instead of one fetched range.
    */
  private[parquet] case class ChunkPlan(
      field: ParquetField.Primitive,
      meta: ColumnChunkMeta,
      start: Long,
      length: Long,
      windowSize: Option[Int]
  ):
    def windowed: Boolean = windowSize.isDefined

  private[parquet] case class Plan(
      rowGroup: RowGroupMeta,
      fields: IndexedSeq[ParquetField],
      chunks: IndexedSeq[ChunkPlan],
      ranges: IndexedSeq[FetchRange]
  )

  private def selectedFields(options: ParquetReadOptions): IndexedSeq[ParquetField] =
    options.columns match
      case None =>
        schema.fields
      case Some(names) =>
        ColumnSelection.fields(schema, names, source.name)

  private def leaves(f: ParquetField): Seq[ParquetField.Primitive] = FilteredBatches.leaves(f)

  /**
    * @param skipsPages
    *   the chunks to read page by page, as a [[SelectiveCursor]] likely skips pages of them, when
    *   the source reads small ranges well
    */
  private[parquet] def planRowGroup(
      index: Int,
      options: ParquetReadOptions,
      skipsPages: (ParquetField.Primitive, ColumnChunkMeta) => Boolean = noPagesToSkip
  ): Plan =
    checkIndex(index)
    val rg     = rowGroups(index)
    val fields = selectedFields(options)
    if rg.columns.size != schema.columns.size then
      throw ParquetException.corrupt(
        s"row group ${index} has ${rg.columns.size} columns, but the schema has ${schema
            .columns
            .size}"
      )
    val byPage =
      source match
        case s: ByteSource =>
          s.readsSmallRanges
        case _ =>
          false
    val chunks = fields
      .flatMap(leaves)
      .map { p =>
        val meta = rg.columns(p.columnIndex)
        if meta.filePath.isDefined then
          throw ParquetException.unsupported("column chunks stored in other files")
        if meta.isEncrypted then
          throw ParquetException.unsupported("encrypted Parquet columns")
        val start = meta.startOffset
        val len   = meta.totalCompressedSize
        // Written as subtractions of non-negative values, which can't overflow
        if start < 0 || len < 0 || len > Long.MaxValue - start ||
          (fileSize >= 0 && (start > fileSize || len > fileSize - start))
        then
          throw ParquetException.corrupt(
            s"column ${p.pathString} has an invalid range (offset ${start}, ${len} bytes)"
          )
        val window =
          if byPage && len > 16L * pageWindowSize && readsPages(p, meta) && skipsPages(p, meta) then
            Some(pageWindowSize)
          else
            Option.when(len > chunkWindowSize)(chunkWindowSize)
        ChunkPlan(p, meta, start, len, window)
      }
    Plan(rg, fields, chunks, mergeRanges(chunks.filterNot(_.windowed), options.maxMergeGap))

  end planRowGroup

  /** Whether [[selectFirst]] reads a column selectively, not whole because it might be too large */
  private def readsPages(p: ParquetField.Primitive, meta: ColumnChunkMeta): Boolean =
    val listBytes =
      if p.maxRepetitionLevel == 0 then
        0d
      else
        meta.numValues.toDouble * SelectiveCursor.listEntryBytes(p)
    meta.totalUncompressedSize + listBytes <= batchSoftLimit / 2 &&
    !meta.encodings.contains(Encoding.DELTA_BYTE_ARRAY)

  private def mergeRanges(chunks: IndexedSeq[ChunkPlan], maxGap: Int): IndexedSeq[FetchRange] =
    val sorted                    = chunks.sortBy(_.start)
    val out                       = IndexedSeq.newBuilder[FetchRange]
    var cur: Option[(Long, Long)] = None
    sorted.foreach { c =>
      val end = c.start + c.length
      cur match
        case Some((s, e)) if c.start <= e + maxGap && math.max(e, end) - s <= Int.MaxValue =>
          cur = Some((s, math.max(e, end)))
        case Some((s, e)) =>
          out += FetchRange(s, (e - s).toInt)
          cur = Some((c.start, end))
        case None =>
          cur = Some((c.start, end))
    }
    cur.foreach { case (s, e) =>
      out += FetchRange(s, (e - s).toInt)
    }
    out.result()

  // Limits for cutting batches and reading large chunks. Variables so tests can make them small.

  /** A batch ends at the next complete row once a column's values pass this many bytes */
  private[parquet] var batchSoftLimit: Long = 1L << 30

  /** A column never decodes a page that would push its values past this many bytes */
  private[parquet] var batchHardLimit: Long = ValueBuffer.MaxArrayLength.toLong

  /** Chunks larger than this are read in windows of this size, not in one range */
  private[parquet] var chunkWindowSize: Int = 256 * 1024 * 1024

  /** The least to read at once of a chunk that is read page by page: enough for a page header */
  private[parquet] var pageWindowSize: Int = 4 * 1024

  /**
    * Whether filtered reads decode filter columns first and the others only for matching rows.
    * False decodes every column for every row, then filters: kept for tests and benchmarks.
    */
  private[parquet] var lateMaterialization: Boolean = true

  private def chunkInput(c: ChunkPlan, data: Seq[(FetchRange, Array[Byte])]): ChunkInput =
    val (range, bytes) = data
      .find { case (r, _) =>
        r.offset <= c.start && c.start + c.length <= r.offset + r.length
      }
      .getOrElse(throw IllegalStateException(s"No fetched range covers ${c.field.pathString}"))
    if bytes.length < range.length then
      throw ParquetException.corrupt(
        s"${source.name} ended before offset ${range.offset + range.length}"
      )
    ChunkInput.OfArray(bytes, (c.start - range.offset).toInt, c.length)

  /**
    * The batches of a row group, read synchronously. When the source reads into a caller's buffer,
    * the merged ranges go into [[FetchBuffers]], which get them back once the batches end; a caller
    * that stops early leaves them to the GC.
    */
  private def fetchedBatches(
      plan: Plan,
      opts: ParquetReadOptions,
      whole: Boolean,
      sel: Selection,
      choice: RowChoice
  ): Iterator[ColumnBatch] =
    val borrowed = IndexedSeq.newBuilder[Array[Byte]]
    val it       = batches(plan, fetch(plan, borrowed), opts, whole, sel, choice)
    val bufs     = borrowed.result()
    if bufs.isEmpty then
      it
    else
      new Iterator[ColumnBatch]:
        private var released = false
        def hasNext: Boolean =
          val more = it.hasNext
          if !more && !released then
            released = true
            bufs.foreach(FetchBuffers.release)
          more

        def next(): ColumnBatch = it.next()

  /**
    * Reads the merged ranges now; windowed chunks read their windows while they are decoded. Ranges
    * read into pooled buffers are added to `borrowed`.
    */
  private def fetch(
      plan: Plan,
      borrowed: scala.collection.mutable.Builder[Array[Byte], ?]
  ): Map[Int, ChunkInput] =
    val src  = syncSource
    val data = plan
      .ranges
      .map { r =>
        if src.readsInto && r.length <= FetchBuffers.MaxBufferBytes then
          val buf = FetchBuffers.borrow(r.length)
          src.readInto(r.offset, r.length, buf)
          borrowed += buf
          r -> buf
        else
          r -> src.read(r.offset, r.length)
      }
    plan
      .chunks
      .map { c =>
        val in =
          c.windowSize match
            case Some(size) =>
              ChunkInput.Windowed(src.read, c.start, c.length, size)
            case None =>
              chunkInput(c, data)
        c.field.columnIndex -> in
      }
      .toMap

  private def checkRead(r: FetchRange, b: Array[Byte]): Array[Byte] =
    if b.length != r.length then
      throw ParquetException.corrupt(s"${source.name} ended before offset ${r.offset + r.length}")
    b

  /**
    * Reads the windows of a chunk one after another. Each window is read before the next is
    * planned, so a chunk length the file can't back fails at its end instead of planning a range
    * for every window up front.
    */
  private def fetchWindows(c: ChunkPlan): Rx[IndexedSeq[Array[Byte]]] =
    def loop(o: Long, acc: Vector[Array[Byte]]): Rx[IndexedSeq[Array[Byte]]] =
      if o >= c.length then
        Rx.single(acc)
      else
        val r = FetchRange(c.start + o, math.min(chunkWindowSize.toLong, c.length - o).toInt)
        source
          .readAsync(r.offset, r.length)
          .flatMap(b => loop(o + r.length, acc :+ checkRead(r, b)))
    loop(0L, Vector.empty)

  /** Reads the merged ranges and every window of the windowed chunks */
  private def fetchAsync(plan: Plan): Rx[Map[Int, ChunkInput]] =
    val windowed = plan.chunks.filter(_.windowed)
    ParquetFile
      .sequence(
        plan.ranges.map(r => source.readAsync(r.offset, r.length).map(b => r -> checkRead(r, b)))
      )
      .flatMap { data =>
        ParquetFile
          .sequence(windowed.map(c => fetchWindows(c).map(c.field.columnIndex -> _)))
          .map { windows =>
            val segments = windows.toMap
            plan
              .chunks
              .map { c =>
                val in =
                  if c.windowed then
                    ChunkInput.OfSegments(segments(c.field.columnIndex), chunkWindowSize, c.length)
                  else
                    chunkInput(c, data)
                c.field.columnIndex -> in
              }
              .toMap
          }
      }

  end fetchAsync

  /**
    * The batches of a row group, each with the rows that `sel` and `choice` keep. Such a batch may
    * have no rows.
    */
  private def batches(
      plan: Plan,
      inputs: Map[Int, ChunkInput],
      options: ParquetReadOptions,
      whole: Boolean,
      sel: Selection,
      choice: RowChoice
  ): Iterator[ColumnBatch] =
    // A whole row group may use all the space an array has
    // Half the budget, so the next page still fits when a batch is cut
    val soft =
      if whole then
        batchHardLimit
      else
        math.min(batchSoftLimit, options.maxDecodedBytes / 2)
    // Top-level INT32 decimals that Assembly widens to Long are decoded as Long from the start
    val asLong: Set[Int] =
      if !options.int32DecimalAsLong then
        Set.empty
      else
        plan
          .fields
          .collect {
            case p: ParquetField.Primitive if !p.isRepeated && Assembly.isInt32Decimal(p) =>
              p.columnIndex
          }
          .toSet
    // Top-level byte arrays read as dictionary entries only, unless a filter reads them
    val codesOnly: Set[Int] =
      if options.dictionaryCodesOnly.isEmpty then
        Set.empty
      else
        val filterNames = sel.filter.toSeq.flatMap(f => f.extra ++ f.steps.flatMap(_._1)).toSet
        plan
          .fields
          .collect {
            case p: ParquetField.Primitive
                if !p.isRepeated && p.physicalType == PhysicalType.BYTE_ARRAY &&
                  options.dictionaryCodesOnly.contains(p.name) && !filterNames.contains(p.name) =>
              p.columnIndex
          }
          .toSet
    def cursor(c: ChunkPlan, dictionary: Option[ValueBuffer]) = ColumnChunkCursor(
      c.field,
      c.meta,
      inputs(c.field.columnIndex),
      soft,
      batchHardLimit,
      int32AsLong = asLong.contains(c.field.columnIndex),
      dictionaryCodesOnly = codesOnly.contains(c.field.columnIndex),
      verifyChecksums = options.verifyChecksums,
      maxDecodedBytes = options.maxDecodedBytes,
      decodedDictionary = dictionary
    )
    val batchSize =
      if whole then
        ValueBuffer.MaxArrayLength
      else
        options.batchSize.getOrElse(ValueBuffer.MaxArrayLength)
    if sel.positions.isDefined || (sel.filter.isDefined && lateMaterialization) then
      selectFirst(plan, inputs, options, sel, asLong, codesOnly, soft, batchSize, cursor, choice)
    else
      val it = RowGroupBatches(
        plan.fields,
        plan.chunks.map(cursor(_, None)),
        plan.rowGroup.numRows,
        batchSize,
        options.binaryAsString,
        options.int32DecimalAsLong
      )
      val live = ParquetDataset.withoutDeleted(it, choice.deleted, choice.firstRow)
      sel.filter.fold(live)(f => live.map(f(_)))

  end batches

  /**
    * Batches of selected rows: the first filter step's columns, and those a [[SelectiveCursor]]
    * can't read (chunks too large to be sure a batch of them fits), are decoded for every row; the
    * other columns only for the rows still selected. Row positions select rows before any column is
    * decoded, so then the first step's columns are no exception.
    */
  private def selectFirst(
      plan: Plan,
      inputs: Map[Int, ChunkInput],
      options: ParquetReadOptions,
      sel: Selection,
      asLong: Set[Int],
      codesOnly: Set[Int],
      soft: Long,
      batchSize: Int,
      cursor: (ChunkPlan, Option[ValueBuffer]) => ColumnChunkCursor,
      choice: RowChoice
  ): Iterator[ColumnBatch] =
    val filterSteps = sel.filter.fold(IndexedSeq.empty)(_.steps)
    // The most rows a column is decoded for
    val maxRows = choice.countWanted(plan.rowGroup.numRows)
    // A name read twice is decoded once
    val fields = plan.fields.distinctBy(_.name)
    val byName = fields.map(f => f.name -> f).toMap
    // A column is read selectively unless its decoded values might pass the soft limit, which
    // only ColumnChunkCursor cuts batches at
    val selective = scala.collection.mutable.Map.empty[Int, SelectiveCursor]
    val chunks    = plan.chunks.map(c => c.field.columnIndex -> c).toMap
    // Columns that a ColumnChunkCursor surely decodes in one batch. Its levels, null positions, and
    // indexes take less than 32 bytes per row, and its scratch arrays no more than the values.
    val inBulk                               = scala.collection.mutable.Set.empty[Int]
    def selectable(f: ParquetField): Boolean = leaves(f).forall { p =>
      val c = chunks(p.columnIndex)
      val s = SelectiveCursor(
        c.field,
        c.meta,
        inputs(p.columnIndex),
        int32AsLong = asLong.contains(p.columnIndex),
        dictionaryCodesOnly = codesOnly.contains(p.columnIndex),
        verifyChecksums = options.verifyChecksums,
        maxDecodedBytes = options.maxDecodedBytes
      )
      selective(p.columnIndex) = s
      // The bound of a list column covers all it allocates, which maxDecodedBytes limits
      val limit =
        if p.maxRepetitionLevel == 0 then
          math.min(soft, batchSoftLimit)
        else
          math.min(math.min(soft, batchSoftLimit), options.maxDecodedBytes)
      if s.decodedBound(plan.rowGroup.numRows) <=
          math.min(limit, options.maxDecodedBytes / 2) - 32L * plan.rowGroup.numRows
      then
        inBulk += p.columnIndex
      s.decodedBound(maxRows) <= limit
    }
    val firstNames =
      if choice.wanted.isDefined then
        Set.empty[String]
      else
        filterSteps.head._1.toSet
    val eager      = fields.filter(f => firstNames.contains(f.name) || !selectable(f))
    val eagerNames = eager.map(_.name).toSet
    val steps      = filterSteps.map { (names, rf) =>
      FilterStep(names.map(byName).filterNot(f => eagerNames.contains(f.name)).toIndexedSeq, rf)
    }
    val stepNames = filterSteps.flatMap(_._1).toSet
    val payload   = fields.filterNot(f => eagerNames.contains(f.name) || stepNames.contains(f.name))
    val eagerLeaves = eager.flatMap(leaves).map(_.columnIndex).toSet
    val output      =
      sel.filter match
        case Some(f) =>
          f.output.getOrElse(fields)
        case None =>
          plan.fields
    FilteredBatches(
      output,
      eager,
      plan
        .chunks
        .filter(c => eagerLeaves.contains(c.field.columnIndex))
        .distinctBy(_.field.columnIndex)
        .map(cursor(_, None)),
      steps,
      payload,
      selective.toMap.filterNot((i, _) => eagerLeaves.contains(i)),
      i => Option.when(inBulk.contains(i))(cursor(chunks(i), selective(i).decodedDictionary)),
      i => pageGap(chunks(i).field, chunks(i).meta, plan.rowGroup.numRows),
      plan.rowGroup.numRows,
      batchSize,
      options.binaryAsString,
      options.int32DecimalAsLong,
      choice
    )

  end selectFirst

  private def wholeRowGroup(index: Int, it: Iterator[ColumnBatch]): ColumnBatch =
    val numRows = rowGroups(index).numRows
    if numRows > ValueBuffer.MaxArrayLength then
      throw ParquetException.unsupported(
        s"reading row group ${index} (${numRows} rows) as one batch. Use readBatches, which splits it"
      )
    val b = it.next()
    if it.hasNext then
      throw ParquetException.unsupported(
        s"reading row group ${index} as one batch: a column has more than 2 GiB of values, or more than ParquetReadOptions.maxDecodedBytes. Use readBatches, which splits it"
      )
    b

end ParquetFile

object ParquetFile:
  private[parquet] final val Magic          = "PAR1".getBytes("US-ASCII")
  private[parquet] final val EncryptedMagic = "PARE".getBytes("US-ASCII")
  // Most footers fit in this, so opening a file takes one read
  private[parquet] final val TailReadSize = 64 * 1024

  private[cloud] def rows[A](
      batch: ColumnBatch,
      weaver: Weaver[A],
      options: ParquetReadOptions
  ): Iterator[A] =
    if batch.numRows == 0 then
      Iterator.empty
    else if batch.columns.exists(hasVariant) then
      // A variant's type varies by row, so its rows go through MessagePack
      val packer = RowPacker(options.binaryAsString)
      Iterator
        .range(0, batch.numRows)
        .map { i =>
          val p = MessagePack.newPacker()
          packer.packRow(p, batch, i)
          val ctx = WeaverContext()
          weaver.unpack(MessagePack.newUnpacker(p.toByteArray), ctx)
          if ctx.hasError then
            throw readError(ctx.getError.get)
          ctx.getLastValue.asInstanceOf[A]
        }
    else
      // Weaver reads the vectors directly, with no MessagePack in between
      val unpacker = VectorUnpacker(batch, options.binaryAsString)
      Iterator
        .range(0, batch.numRows)
        .map { i =>
          unpacker.startRow(i)
          val ctx = WeaverContext()
          weaver.unpack(unpacker, ctx)
          if ctx.hasError then
            throw readError(ctx.getError.get)
          ctx.getLastValue.asInstanceOf[A]
        }

  /** Weaver wraps the error of a corrupt value it read as a string in its own conversion error */
  private def readError(e: Throwable): Throwable =
    e.getCause match
      case p: ParquetException =>
        p
      case _ =>
        e

  private def hasVariant(v: ColumnVector): Boolean =
    v match
      case s: ColumnVector.StructColumn =>
        s.isVariant || s.children.exists(hasVariant)
      case l: ColumnVector.ListColumn =>
        hasVariant(l.elements)
      case m: ColumnVector.MapColumn =>
        hasVariant(m.keys) || hasVariant(m.values)
      case _ =>
        false

  /** Runs the streams one after another and collects their values */
  private[parquet] def sequence[A](rxs: Seq[Rx[A]]): Rx[Seq[A]] =
    rxs.foldLeft(Rx.single(Vector.empty[A])) { (acc, rx) =>
      acc.flatMap(prev => rx.map(prev :+ _))
    }

  private def checkMagic(b: Array[Byte], off: Int, name: String): Unit =
    if java.util.Arrays.equals(java.util.Arrays.copyOfRange(b, off, off + 4), EncryptedMagic) then
      throw ParquetException.unsupported("encrypted Parquet files (encrypted footer)")
    if !java.util.Arrays.equals(java.util.Arrays.copyOfRange(b, off, off + 4), Magic) then
      throw ParquetException(s"${name} is not a Parquet file (no PAR1 magic at the end)")

  /** Where the footer is, given the file's last bytes */
  private[parquet] def footerRange(tail: Array[Byte], size: Long, name: String): (Long, Int) =
    if size < 12 || tail.length < 8 then
      throw ParquetException(s"${name} is too small to be a Parquet file (${size} bytes)")
    checkMagic(tail, tail.length - 4, name)
    val len = Bytes.intLE(tail, tail.length - 8)
    if len <= 0 || len.toLong > size - 12 then
      throw ParquetException.corrupt(s"footer length ${len} does not fit in ${name}")
    (size - 8 - len, len)

  private[parquet] def parseFooter(bytes: Array[Byte], off: Int, len: Int): FileMetaData =
    val r = ByteReader(bytes, off, off + len)
    MetadataDecoder.fileMetaData(CompactProtocol.readStruct(r))

  private def footerFromTail(tail: Array[Byte], size: Long, name: String)(
      readMore: (Long, Int) => Array[Byte]
  ): FileMetaData =
    val (start, len) = footerRange(tail, size, name)
    val tailStart    = size - tail.length
    if start >= tailStart then
      parseFooter(tail, (start - tailStart).toInt, len)
    else
      parseFooter(readMore(start, len), 0, len)

  def open(source: ByteSource): ParquetFile =
    try
      val (tail, size) = source.readTail(TailReadSize)
      val meta         = footerFromTail(tail, size, source.name)(source.read)
      ParquetFile(source, meta, size)
    catch
      case e: Throwable =>
        source.close()
        throw e

  /**
    * Opens a file with a footer parsed earlier, such as `file.metadata` of a previous open. This
    * reads nothing and skips parsing the footer, so a caller that opens the same file many times
    * can keep the footer in a cache.
    *
    * The footer must come from the same file: one rewritten since then reads wrong data or fails.
    * Callers that cache footers decide when an entry is stale, for example by keeping the `size`
    * and `lastModified` of [[wvlet.uni.io.FileSystem.info]] with it. The returned file owns the
    * source and closes it on `close()`. Synchronous reads need a [[ByteSource]].
    */
  def open(source: AsyncByteSource, metadata: FileMetaData): ParquetFile =
    try
      ParquetFile(source, metadata)
    catch
      case e: Throwable =>
        source.close()
        throw e

  def openAsync(source: AsyncByteSource): Rx[ParquetFile] = source
    .readTailAsync(TailReadSize)
    .flatMap { case (tail, size) =>
      val (start, len) = footerRange(tail, size, source.name)
      val tailStart    = size - tail.length
      if start >= tailStart then
        Rx.single(ParquetFile(source, parseFooter(tail, (start - tailStart).toInt, len), size))
      else
        source.readAsync(start, len).map(b => ParquetFile(source, parseFooter(b, 0, len), size))
    }
    .tapOn { case scala.util.Failure(_) =>
      // No ParquetFile owns the source yet, so close it here, as open does
      source.close()
    }

end ParquetFile
