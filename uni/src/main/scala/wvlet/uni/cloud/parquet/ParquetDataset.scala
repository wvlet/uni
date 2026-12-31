package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.CloudException
import wvlet.uni.cloud.delta.*
import wvlet.uni.cloud.iceberg.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.io.CopyGuard
import wvlet.uni.io.FileInfo
import wvlet.uni.io.FileType
import wvlet.uni.io.NoSuchFileException
import wvlet.uni.json.JSON.JSONObject
import wvlet.uni.cloud.parquet.ColumnVector.*
import wvlet.uni.cloud.parquet.column.Assembly
import wvlet.uni.cloud.parquet.column.ValueBuffer
import wvlet.uni.cloud.parquet.format.*
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxParallel
import wvlet.uni.cloud.storage.AzureObjectStore
import wvlet.uni.cloud.storage.CachedObjectStore
import wvlet.uni.cloud.storage.ObjectStore
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.cloud.storage.StorageException
import wvlet.uni.cloud.storage.VendedStorage
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.codec.PrimitiveWeaver

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.LocalTime
import scala.collection.immutable.VectorMap
import scala.util.control.NonFatal

/**
  * A file of a [[ParquetDataset]]
  *
  * @param path
  *   a local path, or an object URI such as `s3://bucket/events/dt=2026-11-20/part-0.parquet`
  * @param size
  *   the size in bytes, or -1 when unknown, as for an object given in a list of files. Column
  *   chunks that end past a known size fail as corrupt before they are read.
  * @param partitions
  *   the values of the `key=value` folders above the file, typed as the dataset's partition
  *   columns; null for `__HIVE_DEFAULT_PARTITION__`
  * @param stats
  *   whole-file statistics a table format records for the file (Iceberg manifests), used to skip
  *   the file before it is opened; None when there are none. A Delta table's files have None here,
  *   though filters skip them by the statistics in the table's log
  */
case class DatasetFile(
    path: String,
    size: Long,
    partitions: VectorMap[String, Any],
    stats: Option[DatasetFile.Stats] = None,
    /**
      * The bucket of the file's rows for each column of [[ParquetDataset.bucketCounts]] (an Iceberg
      * `bucket[N]` partition, [[wvlet.uni.cloud.iceberg.IcebergBucket]]). A column without one has
      * only NULLs in the file
      */
    buckets: Map[String, Int] = Map.empty
)

object DatasetFile:
  /**
    * Statistics of a whole data file
    *
    * @param numRows
    *   the number of rows in the file
    * @param columns
    *   the statistics of top-level primitive columns by name, with min and max in the PLAIN
    *   encoding of the dataset's column type. A column that isn't listed has unknown statistics
    */
  case class Stats(numRows: Long, columns: Map[String, ColumnStats])

  /**
    * A column's bounds over a whole file. `min` and `max` may be looser than the actual values (as
    * Iceberg truncates string bounds), but never inside them
    */
  case class ColumnStats(
      min: Option[Array[Byte]],
      max: Option[Array[Byte]],
      nullCount: Option[Long]
  )

/**
  * Row groups of a dataset read on demand. Each call reads the next row group that has rows to
  * read; an empty Seq means its rows were all filtered out. None means the read is done.
  */
private[parquet] trait DatasetBatchReader:
  def nextRowGroup(): Rx[Option[Seq[ColumnBatch]]]

  /** Closes the open file; later calls return None */
  def close(): Unit

/**
  * The Parquet files under a local directory or an object store prefix, read as one table. Open it
  * with [[Parquet.dataset]].
  *
  * Folders named `key=value` become partition columns, appended after the files' columns. A
  * [[ParquetFilter]] on a partition column skips whole files before they are opened; on other
  * columns it skips row groups by statistics, as it does for one file. With
  * [[ParquetReadOptions.withFilter]], the remaining rows are then filtered exactly, after missing
  * columns become nulls and narrow columns are widened. Columns are matched by name across files: a
  * file without a selected column reads it as nulls, and a column whose type differs between files
  * is an error.
  *
  * Synchronous reads open one file at a time and close it before the next. Footers are fetched
  * several at a time (see [[ParquetDatasetOptions.withPrefetch]]): on the JVM for every read, and
  * on Scala.js and Scala Native for the `...Async` reads. Rows come in file order (files are sorted
  * by path), then row group order.
  *
  * Close the dataset when done: it closes the object store if the dataset created it, and any file
  * an unfinished read left open. A store passed to [[Parquet.dataset]] is left open.
  */
class ParquetDataset private[parquet] (
    /** The directory or prefix the files were listed from, ending with `/` */
    val root: String,
    val files: IndexedSeq[DatasetFile],
    /** Partition columns, in folder order */
    val partitionColumns: IndexedSeq[ParquetField.Primitive],
    store: Option[ObjectStore],
    ownsStore: Boolean,
    prefetch: Int,
    /** The columns `_common_metadata` records, the schema of a dataset without files */
    metadataFields: IndexedSeq[ParquetField] = IndexedSeq.empty,
    /**
      * A table's columns, for a table format that records its schema (Iceberg, Delta): the schema
      * lists these in this order, with types from the files, so columns that the table dropped are
      * hidden, and one that no file has reads as null
      */
    tableFields: Option[IndexedSeq[ParquetField]] = None,
    /** Columns each file must hold, since no partition value fills them */
    requiredInFiles: Set[String] = Set.empty,
    /** For an Iceberg table: how files map to the table's columns by field ID */
    fieldIds: IcebergTable.FieldIds = IcebergTable.FieldIds.empty,
    /** An Iceberg table's properties; empty for other datasets */
    val tableProperties: Map[String, String] = Map.empty,
    /**
      * Values for top-level columns a file lacks, in place of null: an Iceberg column's
      * `initial-default` (see [[IcebergTable.Resolved.defaults]])
      */
    columnDefaults: Map[String, Any] = Map.empty,
    /**
      * Deleted row positions of each file (sorted), from an Iceberg table's delete files or a Delta
      * table's deletion vectors
      */
    rowDeletes: Map[String, Array[Long]] = Map.empty,
    /** The equality deletes of each file, from an Iceberg table's equality-delete files */
    equalityDeletes: IcebergDeletes.Equalities = Map.empty,
    /** The row ID of each file's first row, for an Iceberg table with row lineage (version 3) */
    firstRowIds: Map[String, Long] = Map.empty,
    /**
      * The columns every file is bucketed by, with their bucket counts: an Iceberg table whose live
      * files' partition specs all have a `bucket[N]` field of the column with the same N. Each
      * file's [[DatasetFile.buckets]] tells its bucket
      */
    val bucketCounts: Map[String, Int] = Map.empty,
    /** See [[ParquetDatasetOptions.footerReader]] */
    footerReader: Option[DatasetFile => FileMetaData] = None,
    /** For a Delta table: how files map to the table's columns */
    deltaColumns: Option[DeltaColumns] = None,
    /** The file statistics of a Delta table, which its files' [[DatasetFile.stats]] leave out */
    deltaStats: Option[DeltaStats] = None,
    /** See [[ParquetDatasetOptions.strictSchema]] */
    strictSchema: Boolean = false,
    /**
      * The snapshot of an Iceberg table that this dataset reads; none for a table without a
      * snapshot, and for other datasets. Rows made from it can be written back with
      * [[ParquetDatasetWriteOptions.withExpectedSnapshot]]
      */
    val snapshotId: Option[Long] = None
) extends AutoCloseable:
  import ParquetDataset.*

  private val partitionKeys: Set[String] = partitionColumns.map(_.name).toSet

  private val footers   = scala.collection.mutable.HashMap.empty[String, FileMetaData]
  private val openFiles = scala.collection.mutable.LinkedHashSet.empty[ParquetFile]

  /** The union of every file's columns, matched by name, followed by the partition columns */
  lazy val schema: ParquetSchema = prepare(ParquetReadOptions.default).schema

  /**
    * The columns of an Iceberg table as its schema declares them, with their required flags (which
    * [[schema]] relaxes for partition columns), for writing rows back to the table
    */
  private[cloud] def tableSchema: ParquetSchema = declaredSchema.getOrElse(schema)

  /**
    * The columns that an Iceberg or Delta table's metadata declares, without reading any file: for
    * planning a read whose filters skip files, whose footers [[schema]] would read too. The names
    * and their order are those of [[schema]]. A column has the type the table declares, though a
    * file may store it differently (an INT96 timestamp); a Delta partition column has the type that
    * [[partitionColumns]] gives. None for a dataset whose columns are known only from its files: a
    * folder, or a Delta table with a column type that Uni can't write
    */
  def declaredSchema: Option[ParquetSchema] = tableFields.map(fs =>
    ParquetSchema(
      ParquetField.Group("schema", Repetition.REQUIRED, None, Seq.empty, 0, 0, fs.toIndexedSeq)
    )
  )

  /**
    * The files a read with these options opens: all of them, minus those whose partition values
    * can't match the row group filter. No file is opened to answer this.
    */
  def selectFiles(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): IndexedSeq[DatasetFile] = selectByPartition(options).map(_.file)

  /**
    * A dataset of only these files of [[files]], with the same columns: for reading a table file by
    * file, as a copy-on-write update does before [[ParquetDatasetWriteOptions.withReplacedFiles]].
    * It shares this dataset's object store and leaves it open.
    */
  def withFiles(selected: Seq[DatasetFile]): ParquetDataset =
    val known = files.map(_.path).toSet
    selected.foreach { f =>
      require(known.contains(f.path), s"${f.path} is not a file of ${root}")
    }
    ParquetDataset(
      root,
      selected.toIndexedSeq,
      partitionColumns,
      store,
      ownsStore = false,
      prefetch,
      metadataFields,
      tableFields,
      requiredInFiles,
      fieldIds,
      tableProperties,
      columnDefaults,
      rowDeletes,
      equalityDeletes,
      firstRowIds,
      bucketCounts,
      footerReader,
      deltaColumns,
      deltaStats,
      strictSchema,
      snapshotId
    )

  /**
    * The rows a filter matches that the table hasn't deleted yet, by file: each file with matches,
    * their positions in the file (sorted), and the positions its delete files already delete. For
    * committing row deletes; an Iceberg table's dataset only. Only the filter's columns are read,
    * with their page CRCs checked, so a damaged page can't pick the rows to delete.
    */
  private[cloud] def matchingPositions(
      filter: ParquetFilter
  ): IndexedSeq[(DatasetFile, Array[Long], Array[Long])] =
    val found = IndexedSeq.newBuilder[(DatasetFile, Array[Long], Array[Long])]
    scanMatches[Nothing](
      ParquetReadOptions.default.withVerifyChecksums(true).withColumns().withFilter(filter),
      None
    ) { m =>
      found += ((m.file, m.positions, m.deleted))
    }
    found.result()

  /**
    * Calls `each` with the rows a filter matches that the table hasn't deleted yet, one file at a
    * time: every column of the rows, their positions, and their row IDs. For committing row
    * updates; an Iceberg table's dataset only. `decode` turns a batch of matching rows into rows,
    * such as maps ([[ColumnBatch.rows]]) or case classes. Page CRCs are checked, since the rows are
    * written again with new ones.
    */
  private[cloud] def foreachMatchingRows[R](
      filter: ParquetFilter,
      decode: ColumnBatch => Iterator[R]
  )(each: ParquetDataset.MatchedRows[R] => Unit): Unit =
    scanMatches(
      ParquetReadOptions.default.withVerifyChecksums(true).withFilter(filter),
      Some(decode)
    )(each)

  /**
    * What reading a data file's live rows depends on: the positions its delete files delete, the
    * equality-delete files that apply to it, and its first row ID. A row change whose files are
    * still live with the same state can commit on a newer table version without reading again.
    */
  private[cloud] def readState(path: String): ParquetDataset.ReadState = ParquetDataset.ReadState(
    rowDeletes.getOrElse(path, Array.emptyLongArray).toIndexedSeq,
    equalityDeletes.getOrElse(path, IndexedSeq.empty).map(_.source).sorted,
    firstRowIds.get(path)
  )

  /**
    * Whether this file of [[files]] read alone as a plain Parquet file, its columns matched by
    * name, holds the dataset's rows of the file: no delete removes its rows (Iceberg position or
    * equality deletes, deletion vectors), its columns have the dataset's names (no Iceberg column
    * or struct field was renamed or dropped since it was written; row lineage columns aside), no
    * column it lacks has an `initial-default`, and it holds every column the dataset needs from it.
    * A dataset of `key=value` folders takes partition values from the folders, so its files are
    * plain only without partitions; an Iceberg table's identity partition columns are in its files.
    * Top-level and nested columns a file lacks are nulls in the dataset, and narrower types are
    * widened, as [[schema]] describes. Lets a reader split such files into row groups and read them
    * with [[ParquetFile]], reading only the other files through the dataset. Reads the file's
    * footer synchronously (not in browsers), which the dataset then keeps for its own reads.
    */
  def readsAsPlainFile(file: DatasetFile): Boolean =
    require(filePaths.contains(file.path), s"${file.path} is not a file of ${root}")
    !rowDeletes.get(file.path).exists(_.nonEmpty) &&
    !equalityDeletes.get(file.path).exists(_.nonEmpty) && {
      val raw =
        if fieldIds.known.isEmpty && deltaColumns.isEmpty then
          // No mapping: the cached footer is the file's own
          footer(file)
        else
          // The cached footer has the table's names already: read the file's own
          val m = rawFooter(file)
          cache(file, m)
          m
      val renamed = withTableNames(file, raw)
      val names   = topLevel(raw).map(raw.schema(_).name)
      raw
        .schema
        .indices
        .forall(j =>
          raw.schema(j).fieldId.exists(isReservedId) || renamed.schema(j).name == raw.schema(j).name
        ) &&
      tableFields.forall { ts =>
        // Files without field IDs keep the names of dropped fields
        ParquetSchema
          .fromElements(raw.schema)
          .fields
          .filterNot(_.fieldId.exists(isReservedId))
          .forall(f => ts.find(_.name == f.name).exists(holdsOnlyTableFields(f, _)))
      } && (
        partitionColumns.isEmpty ||
          tableFields.isDefined && partitionColumns.forall(c => names.contains(c.name))
      ) && requiredInFiles.forall(names.contains) && columnDefaults.keys.forall(names.contains)
    }

  end readsAsPlainFile

  private lazy val filePaths: Set[String] = files.map(_.path).toSet

  /** The files a filter may match, by partition values and statistics, without reading them */
  private[cloud] def candidateFiles(filter: ParquetFilter): Set[String] =
    selectByPartition(ParquetReadOptions.default.withFilter(filter)).map(_.file.path).toSet

  private def scanMatches[R](
      options: ParquetReadOptions,
      decode: Option[ColumnBatch => Iterator[R]]
  )(each: ParquetDataset.MatchedRows[R] => Unit): Unit =
    val withRows = decode.isDefined
    val selected = selectByPartition(options)
    val metas    = selected.map(s => footer(s.file))
    val plan     = buildPlan(options, selected, metas)
    selected
      .zip(metas)
      .foreach { (s, meta) =>
        val deleted = rowDeletes.getOrElse(s.file.path, Array.emptyLongArray)
        val found   = scala.collection.mutable.ArrayBuilder.ofLong()
        val rows    = IndexedSeq.newBuilder[R]
        val rowIds  = IndexedSeq.newBuilder[Any]
        val file    = ParquetFile(wrapErrors(s.file)(openSource(s.file)), meta, s.file.size)
        try
          wrapErrors(s.file) {
            val opts = fileOptions(s, plan, file.schema)
            file
              .selectRowGroups(opts)
              .foreach { i =>
                val groupStart = file.rowGroups.take(i).map(_.numRows).sum
                val inGroup    = scala.collection.mutable.ArrayBuilder.ofLong()
                var start      = groupStart
                val batches    =
                  if opts.columns.exists(_.isEmpty) then
                    emptyBatches(file.rowGroups(i).numRows, opts)
                  else
                    file.rowGroupBatches(i, opts)
                batches.foreach { b =>
                  // The positions of the batch's rows that aren't deleted, then fewer at each step
                  var positions = livePositions(deleted, start, b.numRows)
                  var out       = toOutput(dropRows(b, deleted, start), s.file, plan)
                  start += b.numRows
                  equalityDeletes
                    .get(s.file.path)
                    .foreach { ds =>
                      val kept = notEqual(out, ds, plan)
                      positions = kept.map(positions(_))
                      out = ColumnBatch(kept.length, out.columns.map(ColumnVector.take(_, kept)))
                    }
                  if s.rowResidual.isDefined then
                    plan
                      .rowFilter
                      .foreach { f =>
                        val m    = f.matches(out)
                        val kept = scala.collection.mutable.ArrayBuilder.ofInt()
                        var r    = 0
                        while r < m.length do
                          if m(r) then
                            kept += r
                          r += 1
                        val ks = kept.result()
                        positions = ks.map(positions(_))
                        if withRows then
                          out = ColumnBatch(ks.length, out.columns.map(ColumnVector.take(_, ks)))
                      }
                  inGroup ++= positions
                  decode.foreach(d => rows ++= d(out))
                }
                val matched = inGroup.result()
                found ++= matched
                if withRows && matched.nonEmpty then
                  val inherited = ParquetDataset.Inherited(firstRowIds.get(s.file.path), None)
                  val lineage   =
                    lineageOf(file, i, groupStart, inherited, options.verifyChecksums)(matched)
                  rowIds ++= matched.indices.map(lineage.rowId)
              }
          }
          val positions = found.result()
          if positions.nonEmpty then
            each(
              ParquetDataset.MatchedRows(
                s.file,
                positions,
                deleted,
                if withRows then
                  rows.result()
                else
                  IndexedSeq.empty
                ,
                rowIds.result()
              )
            )
        finally
          file.close()
        end try
      }

  end scanMatches

  /**
    * Reads every row of one file that the table hasn't deleted, with all of the dataset's columns,
    * passing each batch with its rows' lineage when `inherited` is given (see [[lineageOf]]). For
    * compacting an Iceberg table, whose new files keep the rows' lineage. `verifyChecksums` checks
    * the CRC of every page (see [[ParquetReadOptions.verifyChecksums]]).
    */
  private[cloud] def foreachLiveBatch(
      file: DatasetFile,
      inherited: Option[ParquetDataset.Inherited] = None,
      verifyChecksums: Boolean = true
  )(f: (ColumnBatch, Option[ParquetDataset.Lineage]) => Unit): Unit =
    val options  = ParquetReadOptions.default.withVerifyChecksums(verifyChecksums)
    val selected = IndexedSeq(Selected(file, None, None))
    val metas    = selected.map(s => footer(s.file))
    val plan     = buildPlan(options, selected, metas)
    val s        = selected.head
    val deleted  = rowDeletes.getOrElse(file.path, Array.emptyLongArray)
    val pf       = ParquetFile(wrapErrors(file)(openSource(file)), metas.head, file.size)
    try
      wrapErrors(file) {
        val opts  = fileOptions(s, plan, pf.schema)
        var start = 0L
        pf.rowGroups
          .indices
          .foreach { i =>
            val lineage = inherited.map(lineageOf(pf, i, start, _, verifyChecksums))
            val batches =
              if opts.columns.exists(_.isEmpty) then
                emptyBatches(pf.rowGroups(i).numRows, opts)
              else
                pf.rowGroupBatches(i, opts)
            batches.foreach { b =>
              var positions = livePositions(deleted, start, b.numRows)
              var out       = toOutput(dropRows(b, deleted, start), file, plan)
              start += b.numRows
              equalityDeletes
                .get(file.path)
                .foreach { ds =>
                  val rows = notEqual(out, ds, plan)
                  positions = rows.map(positions(_))
                  out = ColumnBatch(rows.length, out.columns.map(ColumnVector.take(_, rows)))
                }
              if out.numRows > 0 then
                f(out, lineage.map(_(positions)))
            }
          }
      }
    finally pf.close()
    end try

  end foreachLiveBatch

  /**
    * The row lineage (format version 3) of rows in one row group of a file, starting at position
    * `groupStart`, as a function from their positions in the file: each row's stored `_row_id` and
    * `_last_updated_sequence_number`, or else the inherited value. Reads only the group's stored
    * lineage columns, so memory doesn't grow with the file.
    */
  private def lineageOf(
      pf: ParquetFile,
      rowGroup: Int,
      groupStart: Long,
      inherited: ParquetDataset.Inherited,
      verifyChecksums: Boolean
  ): Array[Long] => ParquetDataset.Lineage =
    val stored = longColumnsOf(
      pf,
      rowGroup,
      Seq(RowIdFieldId, LastUpdatedFieldId),
      ParquetReadOptions.default.withVerifyChecksums(verifyChecksums)
    )
    positions =>
      def column(k: Int, fallback: Long => Option[Long]): (Array[Long], Array[Boolean]) =
        val n      = positions.length
        val values = Array.ofDim[Long](n)
        val nulls  = Array.ofDim[Boolean](n)
        var r      = 0
        while r < n do
          val p  = positions(r)
          val at = (p - groupStart).toInt
          stored(k) match
            case Some((vs, ns)) if !ns(at) =>
              values(r) = vs(at)
            case _ =>
              fallback(p) match
                case Some(v) =>
                  values(r) = v
                case None =>
                  nulls(r) = true
          r += 1
        (values, nulls)
      val (ids, idNulls)   = column(0, p => inherited.firstRowId.map(_ + p))
      val (seqs, seqNulls) = column(1, _ => inherited.sequence)
      ParquetDataset.Lineage(ids, idNulls, seqs, seqNulls)

  end lineageOf

  /**
    * The values and null flags, in one row group, of the file's top-level INT64 columns with these
    * field IDs (None for an ID the file lacks)
    */
  private def longColumnsOf(
      pf: ParquetFile,
      rowGroup: Int,
      fieldIds: Seq[Int],
      options: ParquetReadOptions
  ): Seq[Option[(Array[Long], Array[Boolean])]] =
    val names = fieldIds.map(id =>
      pf.schema
        .fields
        .collectFirst {
          case p: ParquetField.Primitive
              if p.fieldId.contains(id) && p.physicalType == PhysicalType.INT64 =>
            p.name
        }
    )
    val wanted = names.flatten
    if wanted.isEmpty then
      names.map(_ => None)
    else
      val n      = pf.rowGroups(rowGroup).numRows.toInt
      val values = wanted.map(_ => Array.ofDim[Long](n))
      val nulls  = wanted.map(_ => Array.ofDim[Boolean](n))
      var at     = 0
      pf.rowGroupBatches(rowGroup, options.withColumns(wanted*))
        .foreach { b =>
          wanted
            .indices
            .foreach { k =>
              val c = b.column(wanted(k)).asInstanceOf[ColumnVector.LongColumn]
              var r = 0
              while r < b.numRows do
                values(k)(at + r) = c.getLong(r)
                nulls(k)(at + r) = c.isNull(r)
                r += 1
            }
          at += b.numRows
        }
      val byName = wanted.indices.map(k => wanted(k) -> (values(k), nulls(k))).toMap
      names.map(_.map(byName))

  end longColumnsOf

  override def close(): Unit =
    val toClose = synchronized {
      val fs = openFiles.toSeq
      openFiles.clear()
      fs
    }
    try toClose.foreach(_.close())
    finally
      if ownsStore then
        store.foreach(_.close())

  // ---- Synchronous reading ----

  /**
    * Reads the selected files' row groups in order. Each batch has the dataset's selected columns:
    * a file's own vectors, nulls for columns the file lacks, and constant partition columns.
    */
  def readBatches(options: ParquetReadOptions = ParquetReadOptions.default): Iterator[ColumnBatch] =
    val selected = selectByPartition(options)
    val metas    = selected.map(s => footer(s.file))
    val plan     = buildPlan(options, selected, metas)
    selected
      .iterator
      .zip(metas.iterator)
      .flatMap { case (s, meta) =>
        fileBatches(s, meta, plan)
      }

  /**
    * Reads every row into `A` through Weaver. Columns, including partitions, match fields by name.
    */
  def readAs[A](options: ParquetReadOptions = ParquetReadOptions.default)(using
      weaver: Weaver[A]
  ): Iterator[A] = readBatches(options).flatMap(b => ParquetFile.rows(b, weaver, options))

  /** Reads every row as a map from column name to value, as [[ParquetFile.readRows]] does */
  def readRows(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Iterator[Map[String, Any]] = readBatches(options).flatMap(_.rows)

  /** Reads every row as a JSON object. See [[ParquetJson]] for how values map to JSON. */
  def readJson(options: ParquetReadOptions = ParquetReadOptions.default): Iterator[JSONObject] =
    readRows(options).map(ParquetJson.fromRow)

  // ---- Asynchronous reading ----

  /** The dataset schema, as [[schema]], reading footers asynchronously */
  def schemaAsync: Rx[ParquetSchema] = prepareAsync(ParquetReadOptions.default).map(_._1.schema)

  /** Emits the batches of the selected files in order, as [[readBatches]] does */
  def readBatchesAsync(options: ParquetReadOptions = ParquetReadOptions.default): Rx[ColumnBatch] =
    prepareAsync(options).flatMap { case (plan, files) =>
      Rx.concatRx(files.map((s, meta) => fileBatchesAsync(s, meta, plan)))
    }

  /** Emits every row decoded into `A` */
  def readAsAsync[A](
      options: ParquetReadOptions = ParquetReadOptions.default
  )(using weaver: Weaver[A]): Rx[A] = readBatchesAsync(options).flatMap(b =>
    Rx.fromSeq(ParquetFile.rows(b, weaver, options).toSeq)
  )

  /** Emits every row as a map from column name to value */
  def readRowsAsync(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[Map[String, Any]] = readBatchesAsync(options).flatMap(b => Rx.fromSeq(b.rows.toSeq))

  /** Emits every row as a JSON object */
  def readJsonAsync(options: ParquetReadOptions = ParquetReadOptions.default): Rx[JSONObject] =
    readRowsAsync(options).map(ParquetJson.fromRow)

  /** All rows decoded into `A`, collected into one Seq */
  def readAllAsync[A](options: ParquetReadOptions = ParquetReadOptions.default)(using
      weaver: Weaver[A]
  ): Rx[Seq[A]] = collect(readBatchesAsync(options))(b => ParquetFile.rows(b, weaver, options))

  /** All rows as maps from column name to value, collected into one Seq */
  def readAllRowsAsync(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[Seq[Map[String, Any]]] = collect(readBatchesAsync(options))(_.rows)

  /**
    * A reader the caller pulls one row group at a time, for consumers that need backpressure (the
    * npm facade's AsyncIterable). `readBatchesAsync` pushes every batch as soon as it is read.
    */
  private[cloud] def batchReaderAsync(
      options: ParquetReadOptions = ParquetReadOptions.default
  ): Rx[DatasetBatchReader] = prepareAsync(options).map { (plan, files) =>
    new DatasetBatchReader:
      private var nextFile                 = 0
      private var current: ParquetFile     = null
      private var currentSel: Selected     = null
      private var opts: ParquetReadOptions = null
      private var rowGroups: List[Int]     = Nil
      private var closed                   = false
      private def finishFile(): Unit       =
        if current != null then
          release(current)
          current = null

      /** Opens files (no I/O; footers are cached) until one has a row group left to read */
      private def advance(): Boolean =
        while rowGroups.isEmpty && !closed && (current != null || nextFile < files.size) do
          finishFile()
          if nextFile < files.size then
            val (s, meta) = files(nextFile)
            nextFile += 1
            current = track(ParquetFile(openAsyncSource(s.file), meta, s.file.size))
            val (o, rest) = filteredRead(s, plan, current.schema)
            opts = o
            currentSel = rest
            rowGroups = current.selectRowGroups(opts).toList
        !closed && rowGroups.nonEmpty

      def nextRowGroup(): Rx[Option[Seq[ColumnBatch]]] =
        if !advance() then
          finishFile()
          Rx.single(None)
        else
          val i    = rowGroups.head
          val file = current
          val s    = currentSel
          rowGroups = rowGroups.tail
          liveBatchesAsync(s.file, file, i, opts)
            .map(bs => Some(bs.map(b => finish(b, s, plan)).filter(_.numRows > 0)))
            .recoverWith { case e: Throwable =>
              close()
              Rx.exception(fileError(s.file, e))
            }

      def close(): Unit =
        closed = true
        rowGroups = Nil
        finishFile()
  }

  private def collect[A](batches: Rx[ColumnBatch])(f: ColumnBatch => Iterator[A]): Rx[Seq[A]] =
    batches
      .scan(Vector.empty[A])((acc, b) => acc ++ f(b))
      .lastOption
      .toRx
      .map(_.getOrElse(Vector.empty))

  // ---- Planning ----

  /**
    * A file that passed partition pruning, with what remains of each filter for its row groups.
    * `rowResidual` is None when the partition values alone decide that every row matches.
    */
  private case class Selected(
      file: DatasetFile,
      residual: Option[ParquetFilter],
      rowResidual: Option[ParquetFilter]
  )

  /**
    * What a read produces
    *
    * @param schema
    *   the dataset schema over the selected files
    * @param output
    *   the columns of each batch, in order
    * @param fileColumns
    *   the names of the columns and struct fields read from files (not partitions)
    * @param eval
    *   the output columns, then the columns only the row filter or equality deletes need
    * @param rowFilter
    *   the exact filter, checked against batches of the `eval` columns
    * @param evalIndex
    *   the position of each `eval` column, for finding the key columns of equality deletes
    */
  private case class Plan(
      schema: ParquetSchema,
      output: IndexedSeq[ParquetField],
      fileColumns: IndexedSeq[String],
      options: ParquetReadOptions,
      eval: IndexedSeq[ParquetField],
      rowFilter: Option[ParquetFilter.RowFilter],
      evalIndex: Map[String, Int] = Map.empty
  ):
    val evalIsOutput: Boolean = eval == output

  private def selectByPartition(options: ParquetReadOptions): IndexedSeq[Selected] =
    if options.rowPositions.isDefined then
      throw IllegalArgumentException(
        "withRowPositions names rows of one file, and a dataset can have many. Use Parquet.open"
      )
    if options.rowGroupFilter.isEmpty && options.filter.isEmpty then
      files.map(Selected(_, None, None))
    else
      val types = partitionColumns.map(p => p.name -> p).toMap
      // None: no file matches; Some(None): every row matches; Some(Some(r)): check r
      def residual(f: Option[ParquetFilter], file: DatasetFile): Option[Option[ParquetFilter]] =
        f match
          case None =>
            Some(None)
          case Some(f) =>
            simplify(f, file.partitions, types) match
              case Left(false) =>
                None
              case Left(true) =>
                Some(None)
              case Right(r) =>
                Some(Some(r))
      val filterNames = (options.rowGroupFilter.toSeq ++ options.filter)
        .flatMap(_.columnNames)
        .toSet
      val pruner = StatsPruner.of(
        tableFields,
        options.rowGroupFilter.toSeq ++ options.filter,
        options.binaryAsString
      )
      files.flatMap { file =>
        for
          r   <- residual(options.rowGroupFilter, file)
          row <- residual(options.filter, file)
          if pruner.forall(p =>
            ParquetFilter
              .both(r, row)
              .forall { f =>
                file
                  .stats
                  .orElse(deltaStats.flatMap(_.of(file.path, filterNames)))
                  .forall(p.mayMatch(f, _))
              }
          )
        yield Selected(file, r, row)
      }
    end if

  end selectByPartition

  /**
    * Skips files by the statistics a table format records for them: each file is checked as one row
    * group whose column chunks carry the file's statistics
    */
  private final class StatsPruner(schema: ParquetSchema, binaryAsString: Boolean):
    // Column chunks in columnIndex order, which follows the schema's leaf order
    private val chunks = schema
      .columns
      .sortBy(_.columnIndex)
      .map { c =>
        ColumnChunkMeta(
          c.path,
          c.physicalType,
          Seq.empty,
          CompressionCodec.UNCOMPRESSED,
          0L,
          0L,
          0L,
          0L,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          None,
          false
        )
      }

    /** False only when the file's statistics prove that no row matches `f` */
    def mayMatch(f: ParquetFilter, stats: DatasetFile.Stats): Boolean =
      val columns = chunks.map { c =>
        if c.path.size == 1 then
          stats
            .columns
            .get(c.path.head)
            .map(cs =>
              c.copy(
                numValues = stats.numRows,
                statistics = Some(Statistics(cs.min, cs.max, cs.nullCount, None))
              )
            )
            .getOrElse(c)
        else
          c
      }
      ParquetFilter.mayMatch(
        f,
        schema,
        RowGroupMeta(columns, 0L, stats.numRows, None),
        binaryAsString
      )

  end StatsPruner

  private object StatsPruner:
    /**
      * A pruner for a table dataset (only table formats record file statistics). None when a filter
      * names a column the table doesn't have, so the read reports it instead of skipping files
      */
    def of(
        tableFields: Option[IndexedSeq[ParquetField]],
        filters: Seq[ParquetFilter],
        binaryAsString: Boolean
    ): Option[StatsPruner] = tableFields.flatMap { fs =>
      val schema = ParquetSchema(
        ParquetField.Group("schema", Repetition.REQUIRED, None, Seq.empty, 0, 0, fs)
      )
      Option.when(
        filters.flatMap(_.columnNames).forall(n => ParquetFilter.leaf(schema, n).isRight)
      )(StatsPruner(schema, binaryAsString))
    }

  private def prepare(options: ParquetReadOptions): Plan =
    val selected = selectByPartition(options)
    // Footers are fetched several at a time where threads exist, as the async path does
    ParallelMap(selected.filter(s => cachedFooter(s.file).isEmpty), prefetch)(s => footer(s.file))
    buildPlan(options, selected, selected.map(s => footer(s.file)))

  private def prepareAsync(
      options: ParquetReadOptions
  ): Rx[(Plan, IndexedSeq[(Selected, FileMetaData)])] = Rx
    .single(selectByPartition(options))
    .flatMap { selected =>
      RxParallel
        .parSequenceN(prefetch)(selected.map(s => footerAsync(s.file)))
        .map { metas =>
          (buildPlan(options, selected, metas.toIndexedSeq), selected.zip(metas))
        }
    }

  private def buildPlan(
      options: ParquetReadOptions,
      selected: IndexedSeq[Selected],
      metas: IndexedSeq[FileMetaData]
  ): Plan =
    // A dotted name may refer to a top-level column with that name or to a struct field
    val filterNames                  = options.filter.toSeq.flatMap(_.columnNames)
    def withTops(names: Seq[String]) = names.flatMap(n => Seq(n, n.takeWhile(_ != '.'))).distinct
    // Equality deletes match rows by their key columns, which are read even when not selected
    val keyColumns =
      selected
        .flatMap(s => equalityDeletes.getOrElse(s.file.path, IndexedSeq.empty))
        .flatMap(_.columns)
        .map(_.head)
        .distinct
    val wanted: Option[Set[String]] = options
      .columns
      .map(c => (withTops(c ++ filterNames) ++ keyColumns).toSet -- partitionKeys)
    // Union of the files' top-level fields by name, in first-seen order
    val union   = scala.collection.mutable.LinkedHashMap.empty[String, ParquetField]
    val present = scala.collection.mutable.HashMap.empty[String, Int]
    // The file that set the type at each nested path, for naming files in type errors
    val origins = scala.collection.mutable.HashMap.empty[String, String]
    // Every top-level name in the selected files, for checking filter and column names
    val allNames                        = scala.collection.mutable.LinkedHashSet.empty[String]
    val tableByName                     = tableFields.map(_.map(f => f.name -> f).toMap)
    val tableNames: Option[Set[String]] = tableByName.map(_.keySet)
    // The first file and its columns, which every other file must have in a strict read
    var first = Option.empty[(DatasetFile, IndexedSeq[ParquetField])]
    selected
      .zip(metas)
      .foreach { (s, meta) =>
        val fileFields = ParquetSchema.fromElements(meta.schema).fields
        if strictSchema then
          first match
            case None =>
              first = Some((s.file, fileFields))
            case Some((f, fields)) =>
              schemaDifference(fields, fileFields).foreach { d =>
                throw ParquetException(
                  s"withStrictSchema(true) needs files with the same columns, but ${s
                      .file
                      .path} differs from ${f.path}: ${d}"
                )
              }
        requiredInFiles.foreach { name =>
          if !fileFields.exists(_.name == name) then
            throw ParquetException(
              s"${s
                  .file
                  .path} has no column ${name}, and the table's manifests don't give its value"
            )
        }
        fileFields
          .filter(f => tableNames.forall(_.contains(f.name)))
          .map(f => tableByName.fold(f)(ts => asTable(f, ts(f.name))))
          .foreach { f =>
            allNames += f.name
            if !partitionKeys.contains(f.name) && wanted.forall(_.contains(f.name)) then
              present(f.name) = present.getOrElse(f.name, 0) + 1
              union.get(f.name) match
                case None =>
                  union(f.name) = f
                  origins(f.name) = s.file.path
                case Some(prev) =>
                  union(f.name) = mergeField(prev, f, f.name, s.file.path, origins)
          }
      }
    // A column some files lack reads as null there
    def nullable(f: ParquetField): ParquetField =
      if !f.isRepeated && !f.isOptional && present.getOrElse(f.name, 0) < selected.size then
        withRepetition(f, Repetition.OPTIONAL)
      else
        f
    val columns =
      tableFields match
        case Some(table) =>
          // The table's columns in table order, partition columns included; one that no selected
          // file has reads as null
          table.flatMap { t =>
            partitionColumns.find(_.name == t.name) match
              case Some(p) =>
                Some(p)
              case None if wanted.forall(_.contains(t.name)) =>
                Some(union.get(t.name).map(nullable).getOrElse(nullable(t)))
              case None =>
                None
          }
        case None if files.isEmpty =>
          metadataFields.filterNot(f => partitionKeys.contains(f.name)) ++ partitionColumns
        case None =>
          union.values.map(nullable).toIndexedSeq ++ partitionColumns
    val schema = schemaOf(columns)
    // Unknown names fail here, before any rows are read. A filter may name columns the read
    // doesn't select. With no file selected there are no footers to check names against.
    if selected.nonEmpty then
      val known   = tableNames.getOrElse(allNames.toSet) ++ partitionKeys
      val missing =
        // A dotted name may name a struct field, checked later against the schema
        (options.columns.getOrElse(Seq.empty) ++ options.pruneFilter.toSeq.flatMap(_.columnNames))
          .filterNot(n => known.contains(n) || known.contains(n.takeWhile(_ != '.')))
          .distinct
      if missing.nonEmpty then
        throw IllegalArgumentException(
          s"No column named ${missing.mkString(", ")} in ${root}. Columns: ${(
              tableFields.map(_.map(_.name)).getOrElse(allNames.toSeq) ++ partitionKeys
            ).mkString(", ")}"
        )
    val outputNames =
      options.columns match
        case None =>
          schema.fields.map(_.name)
        case Some(names) if selected.isEmpty =>
          names.filter(n => ParquetFilter.resolve(schema, n).isDefined)
        case Some(names) =>
          names
    val output = ColumnSelection.fields(schema, outputNames, root)
    // The exact filter is checked against the dataset schema, so a file without a column reads it
    // as nulls and a narrow column compares after widening
    val rowFilter = options
      .filter
      .filter(_ => selected.nonEmpty)
      .map(f => ParquetFilter.RowFilter(f, schema, options.binaryAsString))
    val evalNames =
      outputNames ++ (
        if rowFilter.isDefined then
          filterNames.map(ColumnSelection.filterColumn(schema, _))
        else
          Seq.empty
      ).concat(keyColumns).distinct.filterNot(outputNames.contains)
    val eval = ColumnSelection.fields(schema, evalNames, root)
    Plan(
      schema,
      output,
      evalNames.toIndexedSeq.filterNot(partitionKeys.contains),
      options,
      eval,
      rowFilter,
      eval.map(_.name).zipWithIndex.toMap
    )

  end buildPlan

  // ---- Reading files ----

  private def location(file: DatasetFile): Either[IOPath, ObjectUri] =
    store match
      case Some(_) =>
        Right(ObjectUri.parse(file.path))
      case None =>
        Left(IOPath.parse(file.path))

  private def openSource(file: DatasetFile): ByteSource =
    location(file) match
      case Left(p) =>
        ByteSource.ofFile(p)
      case Right(uri) =>
        ByteSource.ofObject(store.get, uri)

  private def openAsyncSource(file: DatasetFile): AsyncByteSource =
    location(file) match
      case Left(p) =>
        ByteSource.ofFile(p)
      case Right(uri) =>
        ByteSource.ofObjectAsync(store.get, uri)

  private def cachedFooter(file: DatasetFile): Option[FileMetaData] = synchronized(
    footers.get(file.path)
  )

  private def cache(file: DatasetFile, meta: FileMetaData): FileMetaData =
    checkRowDeletes(file, meta)
    val m = withTableNames(file, meta)
    synchronized {
      footers(file.path) = m
      m
    }

  /** Deletes of rows the file doesn't have were written for another file, or are corrupt */
  private def checkRowDeletes(file: DatasetFile, meta: FileMetaData): Unit = rowDeletes
    .get(file.path)
    .filter(_.nonEmpty)
    .foreach { positions =>
      // Positions are sorted, and count the rows of the row groups, which the footer's own total
      // may contradict
      val rows = meta.rowGroups.map(_.numRows).sum
      if positions.head < 0 || positions.last >= rows then
        val bad =
          if positions.head < 0 then
            positions.head
          else
            positions.last
        throw ParquetException(
          s"The table deletes row ${bad} of ${file.path}, which has ${rows} rows"
        )
    }

  /**
    * For an Iceberg table, the footer with its columns and struct fields named as the table names
    * their field IDs: a renamed one takes its current name, and a dropped one a name no column has.
    * Column chunks follow the schema by position, so the names are all that changes.
    */
  private def byFieldId(file: DatasetFile, meta: FileMetaData): FileMetaData =
    if fieldIds.known.isEmpty || meta.schema.isEmpty then
      meta
    else
      def failByName(): Unit = fieldIds
        .byNameError
        .foreach(e => throw ParquetException(s"${file.path}: ${e}"))
      // Reserved IDs mark metadata columns, such as row lineage's `_row_id`, which stay hidden
      if topLevel(meta).forall(j =>
          meta.schema(j).fieldId.exists(id => fieldIds.known.contains(id) || isReservedId(id))
        )
      then
        renamed(meta, ())(
          (f, _) =>
            f.fieldId match
              case Some(id) =>
                (fieldIds.current.getOrElse(id, IcebergTable.FieldIds.droppedName(id)), ())
              case None =>
                failByName()
                (f.name, ()),
          (_, _) => ()
        )
      else
        failByName()
        meta
      end if

  end byFieldId

  /** For a Delta table, the footer with its columns and struct fields named as the table does */
  private def byDeltaColumns(
      file: DatasetFile,
      meta: FileMetaData,
      columns: DeltaColumns
  ): FileMetaData =
    if meta.schema.isEmpty then
      meta
    else
      if columns.mode == DeltaColumns.Mode.Id &&
        topLevel(meta).forall(meta.schema(_).fieldId.isEmpty)
      then
        throw ParquetException(
          s"${file
              .path} has no field IDs, by which the Delta table ${root} maps its columns (delta.columnMapping.mode = id)"
        )
      renamed[DeltaColumns.Node](meta, columns.root)(columns.find, _.inner(_))

  /** The footer with the names the table has for its columns and struct fields */
  private def withTableNames(file: DatasetFile, meta: FileMetaData): FileMetaData =
    deltaColumns match
      case Some(columns) =>
        byDeltaColumns(file, meta, columns)
      case None =>
        byFieldId(file, meta)

  /**
    * The footer with every column and struct field renamed. `T` is the table's type at a place in
    * the schema: `rename` gives the name of a field of a type and the type below it, and `inner`
    * the type below a list's `element` or a map's `key` or `value`.
    */
  private def renamed[T](meta: FileMetaData, root: T)(
      rename: (ParquetField, T) => (String, T),
      inner: (T, String) => T
  ): FileMetaData =
    val names = meta.schema.map(_.name).toArray
    var pos   = 1
    // Both walk the schema elements in order, with `pos` at the one of `f`
    def visitField(f: ParquetField, parent: T): Unit =
      val (name, t) = rename(f, parent)
      names(pos) = name
      visitType(f, t)
    def visitType(f: ParquetField, t: T): Unit =
      pos += 1
      f match
        case g: ParquetField.Group if isVariant(g) =>
          g.children.foreach(skip)
        case g: ParquetField.Group if Assembly.isList(g) =>
          if isThreeLevel(g) then
            pos += 1
          else if g.children(0).name == s"${g.name}_tuple" then
            // Marks the 2-level layout by the list's name, which may change here
            names(pos) = TwoLevelElement
          visitType(listElement(g), inner(t, "element"))
        case g: ParquetField.Group if Assembly.isMap(g) =>
          pos += 1
          g.children(0)
            .asInstanceOf[ParquetField.Group]
            .children
            .zip(Seq("key", "value"))
            .foreach((c, part) => visitType(c, inner(t, part)))
        case g: ParquetField.Group =>
          g.children.foreach(visitField(_, t))
        case _ =>
    def skip(f: ParquetField): Unit =
      pos += 1
      f match
        case g: ParquetField.Group =>
          g.children.foreach(skip)
        case _ =>
    ParquetSchema.fromElements(meta.schema).fields.foreach(visitField(_, root))
    meta.copy(schema = meta.schema.zip(names).map((e, name) => e.copy(name = name)))

  end renamed

  /** The positions of a footer's top-level schema elements: each is followed by its subtree */
  private def topLevel(meta: FileMetaData): IndexedSeq[Int] =
    val top = IndexedSeq.newBuilder[Int]
    var i   = 1
    while i < meta.schema.size do
      top += i
      var pending = meta.schema(i).numChildren.getOrElse(0)
      i += 1
      while pending > 0 do
        pending += meta.schema(i).numChildren.getOrElse(0) - 1
        i += 1
    top.result()

  private def footer(file: DatasetFile): FileMetaData = cachedFooter(file).getOrElse(
    cache(file, rawFooter(file))
  )

  /** The file's own footer, before [[withTableNames]] */
  private def rawFooter(file: DatasetFile): FileMetaData =
    footerReader match
      case Some(read) =>
        wrapErrors(file)(read(file))
      case None =>
        val f = wrapErrors(file)(ParquetFile.open(openSource(file)))
        try f.metadata
        finally f.close()

  private def footerAsync(file: DatasetFile): Rx[FileMetaData] =
    cachedFooter(file) match
      case Some(m) =>
        Rx.single(m)
      case None if footerReader.isDefined =>
        Rx.single(footer(file))
      case None =>
        Rx.single(openAsyncSource(file))
          .flatMap(ParquetFile.openAsync)
          .map { f =>
            try cache(file, f.metadata)
            finally f.close()
          }
          .recoverWith { case e: Throwable =>
            Rx.exception(fileError(file, e))
          }

  private def track(f: ParquetFile): ParquetFile = synchronized {
    openFiles += f
    f
  }

  private def release(f: ParquetFile): Unit =
    synchronized(openFiles -= f)
    f.close()

  private def fileOptions(s: Selected, plan: Plan, fileSchema: ParquetSchema): ParquetReadOptions =
    plan
      .options
      .copy(
        columns = Some(ColumnSelection.namesInFile(fileSchema, plan.fileColumns)),
        rowGroupFilter = ParquetFilter.both(s.residual, s.rowResidual),
        filter = None
      )

  /**
    * Whether to filter rows while a file is decoded. False filters each file's batches after they
    * are decoded: kept for tests and benchmarks.
    */
  private[parquet] var pushDownFilters: Boolean = true

  /**
    * The options to read a selected file with its row filter, and what [[finish]] still has to
    * check. A conjunct is tested while the file is decoded when the file holds each of its columns
    * as the dataset types it. Others, such as one on a column that widens or that the file lacks,
    * need the dataset's columns.
    */
  private def filteredRead(
      s: Selected,
      plan: Plan,
      fileSchema: ParquetSchema
  ): (ParquetReadOptions, Selected) =
    def sameInFile(name: String): Boolean =
      (ParquetFilter.resolve(fileSchema, name), ParquetFilter.resolve(plan.schema, name)) match
        case (Some(a), Some(b)) =>
          a.map(_.name) == b.map(_.name) && sameShape(a.last, b.last)
        case _ =>
          false
    val opts           = fileOptions(s, plan, fileSchema)
    val (pushed, rest) = s
      .rowResidual
      .toSeq
      .flatMap(ParquetFilter.conjuncts)
      .partition(c => pushDownFilters && c.columnNames.forall(sameInFile))
    (
      opts.copy(filter = ParquetFilter.conjunction(pushed)),
      s.copy(rowResidual = ParquetFilter.conjunction(rest))
    )

  private def fileBatches(s: Selected, meta: FileMetaData, plan: Plan): Iterator[ColumnBatch] =
    new Iterator[ColumnBatch]:
      private var file: ParquetFile         = null
      private var it: Iterator[ColumnBatch] = null
      private var done                      = false

      private def start(): Unit =
        if it == null && !done then
          file = track(ParquetFile(wrapErrors(s.file)(openSource(s.file)), meta, s.file.size))
          val (opts, rest) = filteredRead(s, plan, file.schema)
          it = wrapIterator(
            s.file,
            file
              .selectRowGroups(opts)
              .iterator
              .flatMap(i => liveBatches(s.file, file, i, opts))
              .map(b => finish(b, rest, plan))
              .filter(_.numRows > 0)
          )

      override def hasNext: Boolean =
        start()
        if done then
          false
        else if it.hasNext then
          true
        else
          done = true
          release(file)
          false

      override def next(): ColumnBatch =
        if !hasNext then
          throw java.util.NoSuchElementException()
        it.next()

  private def fileBatchesAsync(s: Selected, meta: FileMetaData, plan: Plan): Rx[ColumnBatch] = Rx
    .single(track(ParquetFile(openAsyncSource(s.file), meta, s.file.size)))
    .flatMap { file =>
      val (opts, rest)                         = filteredRead(s, plan, file.schema)
      val rowGroups: Seq[Rx[Seq[ColumnBatch]]] = file
        .selectRowGroups(opts)
        .map(i => liveBatchesAsync(s.file, file, i, opts))
      val closing: Rx[Seq[ColumnBatch]] = Rx.single {
        release(file)
        Seq.empty
      }
      Rx.concatRx(rowGroups :+ closing)
        .flatMap(bs => Rx.fromSeq(bs.map(b => finish(b, rest, plan)).filter(_.numRows > 0)))
        .recoverWith { case e: Throwable =>
          release(file)
          Rx.exception(fileError(s.file, e))
        }
    }

  /**
    * Row group `i`'s batches without the rows the table deleted; when only partition columns are
    * selected, batches with no columns
    */
  private def liveBatches(
      df: DatasetFile,
      file: ParquetFile,
      i: Int,
      opts: ParquetReadOptions
  ): Iterator[ColumnBatch] =
    val deleted = rowDeletes.getOrElse(df.path, Array.emptyLongArray)
    if opts.columns.exists(_.isEmpty) then
      emptyLiveBatches(file, i, opts, deleted)
    else
      file.rowGroupBatches(i, opts, deleted)

  /** [[liveBatches]], decoded before they are emitted */
  private def liveBatchesAsync(
      df: DatasetFile,
      file: ParquetFile,
      i: Int,
      opts: ParquetReadOptions
  ): Rx[Seq[ColumnBatch]] =
    val deleted = rowDeletes.getOrElse(df.path, Array.emptyLongArray)
    if opts.columns.exists(_.isEmpty) then
      Rx.single(emptyLiveBatches(file, i, opts, deleted).toSeq)
    else
      file.rowGroupBatchesAsync(i, opts, deleted).map(_.toSeq)

  private def emptyLiveBatches(
      file: ParquetFile,
      i: Int,
      opts: ParquetReadOptions,
      deleted: Array[Long]
  ): Iterator[ColumnBatch] = withoutDeleted(
    emptyBatches(file.rowGroups(i).numRows, opts),
    deleted,
    file.firstRow(i)
  )

  private def emptyBatches(numRows: Long, opts: ParquetReadOptions): Iterator[ColumnBatch] =
    val size = opts.batchSize.getOrElse(ValueBuffer.MaxArrayLength).toLong
    Iterator
      .iterate(0L)(_ + size)
      .takeWhile(_ < numRows)
      .map(start => ColumnBatch(math.min(size, numRows - start).toInt, IndexedSeq.empty))

  /**
    * A file's batch as the read returns it: in the plan's columns, without the rows equality
    * deletes remove, with rows filtered
    */
  private def finish(b: ColumnBatch, s: Selected, plan: Plan): ColumnBatch =
    val all =
      equalityDeletes.get(s.file.path) match
        case Some(deletes) =>
          withoutEqual(toOutput(b, s.file, plan), deletes, plan)
        case None =>
          toOutput(b, s.file, plan)
    val kept =
      if s.rowResidual.isDefined then
        plan.rowFilter.fold(all)(_(all))
      else
        all
    if plan.evalIsOutput then
      kept
    else
      // The output fields come first
      ColumnBatch(
        kept.numRows,
        plan.output.zip(kept.columns).map((f, v) => ColumnSelection.prune(v, f))
      )

  /**
    * The batch without the rows whose key columns hold a key of one of the deletes. The batch has
    * the plan's `eval` columns, so a key reads as the row's value after renames, partition values,
    * and defaults
    */
  private def withoutEqual(
      b: ColumnBatch,
      deletes: IndexedSeq[IcebergDeletes.EqualityDelete],
      plan: Plan
  ): ColumnBatch =
    val rows = notEqual(b, deletes, plan)
    if rows.length == b.numRows then
      b
    else
      ColumnBatch(rows.length, b.columns.map(ColumnVector.take(_, rows)))

  /** The indexes of the batch's rows that no equality delete removes, as [[withoutEqual]] */
  private def notEqual(
      b: ColumnBatch,
      deletes: IndexedSeq[IcebergDeletes.EqualityDelete],
      plan: Plan
  ): Array[Int] =
    // Deletes on the same key columns share one key per row
    val groups = deletes
      .groupBy(_.columns)
      .toArray
      .map { (columns, ds) =>
        (
          IcebergDeletes.KeyReader(
            columns.map(p => IcebergDeletes.KeyColumn(b.columns(plan.evalIndex(p.head)), p.tail))
          ),
          ds.toArray
        )
      }
    val keep = scala.collection.mutable.ArrayBuilder.ofInt()
    var r    = 0
    while r < b.numRows do
      var deleted = false
      var g       = 0
      while !deleted && g < groups.length do
        val (reader, ds) = groups(g)
        val key          = reader.key(r)
        var j            = 0
        while !deleted && j < ds.length do
          deleted = ds(j).contains(key)
          j += 1
        g += 1
      if !deleted then
        keep += r
      r += 1
    keep.result()

  end notEqual

  /** The batch with the plan's columns: the file's vectors, nulls, and partition values */
  private def toOutput(b: ColumnBatch, file: DatasetFile, plan: Plan): ColumnBatch =
    val n      = b.numRows
    val byName = b.columns.map(c => c.name -> c).toMap
    ColumnBatch(
      n,
      plan
        .eval
        .map { f =>
          if partitionKeys.contains(f.name) then
            constantVector(f.asInstanceOf[ParquetField.Primitive], file.partitions(f.name), n)
          else
            byName.get(f.name) match
              case Some(v) =>
                conformField(v, f)
              case None =>
                columnDefaults.get(f.name) match
                  case Some(IcebergTable.InvalidDefault(message)) =>
                    throw ParquetException(message)
                  case Some(v) =>
                    defaultColumn(f, v, n, plan.options)
                  case None =>
                    missingColumn(f, n, plan.options)
        }
    )

  /**
    * Nulls for a top-level column a file lacks, of the vector type the file's reader returns for
    * it: a LongColumn for an INT32 decimal read with `int32DecimalAsLong`
    */
  private def missingColumn(f: ParquetField, n: Int, opts: ParquetReadOptions): ColumnVector =
    f match
      case p: ParquetField.Primitive
          if opts.int32DecimalAsLong && !p.isRepeated && Assembly.isInt32Decimal(p) =>
        LongColumn(p, new Array[Long](n), nullFlags(n))
      case _ =>
        nullVector(f, n)

  /**
    * A top-level column a file lacks, filled with its default value in the vector type the file's
    * reader returns for the column's physical type
    */
  private def defaultColumn(
      f: ParquetField,
      v: Any,
      n: Int,
      opts: ParquetReadOptions
  ): ColumnVector =
    def fail(): Nothing =
      throw ParquetException(s"Column ${f.name} of ${root} can't hold its default value ${v}")
    f match
      case p: ParquetField.Primitive if !p.isRepeated =>
        def long: Long =
          v match
            case i: Int =>
              i.toLong
            case l: Long =>
              l
            case b: BigInt if b.isValidLong =>
              b.toLong
            case _ =>
              fail()
        p.physicalType match
          case PhysicalType.BOOLEAN =>
            v match
              case b: Boolean =>
                BooleanColumn(p, Array.fill(n)(b), null)
              case _ =>
                fail()
          case PhysicalType.INT32 =>
            val l = long
            if !l.isValidInt then
              fail()
            if opts.int32DecimalAsLong && Assembly.isInt32Decimal(p) then
              LongColumn(p, Array.fill(n)(l), null)
            else
              IntColumn(p, Array.fill(n)(l.toInt), null)
          case PhysicalType.INT64 =>
            LongColumn(p, Array.fill(n)(long), null)
          case PhysicalType.FLOAT =>
            v match
              case x: Float =>
                FloatColumn(p, Array.fill(n)(x), null)
              case _ =>
                fail()
          case PhysicalType.DOUBLE =>
            v match
              case x: Double =>
                DoubleColumn(p, Array.fill(n)(x), null)
              case _ =>
                fail()
          case _ =>
            val bytes =
              v match
                case b: Array[Byte] =>
                  b
                case d: BigInt if p.physicalType == PhysicalType.FIXED_LEN_BYTE_ARRAY =>
                  // A decimal's unscaled value as big-endian two's complement of the fixed length
                  val raw = d.toByteArray
                  if raw.length > p.typeLength then
                    fail()
                  val pad: Byte =
                    if d.signum < 0 then
                      -1
                    else
                      0
                  Array.fill(p.typeLength - raw.length)(pad) ++ raw
                case _ =>
                  fail()
            constantVector(p, bytes, n)
        end match
      case _ =>
        fail()
    end match

  end defaultColumn

  private def wrapErrors[A](file: DatasetFile)(body: => A): A =
    try
      body
    catch
      case e: Throwable =>
        throw fileError(file, e)

  private def wrapIterator[A](file: DatasetFile, it: Iterator[A]): Iterator[A] =
    new Iterator[A]:
      override def hasNext: Boolean = wrapErrors(file)(it.hasNext)
      override def next(): A        = wrapErrors(file)(it.next())

end ParquetDataset

object ParquetDataset extends wvlet.uni.log.LogSupport:

  /** Batches of all the rows from position `start` on, in order, without the deleted ones */
  private[parquet] def withoutDeleted(
      batches: Iterator[ColumnBatch],
      deleted: Array[Long],
      start: Long
  ): Iterator[ColumnBatch] =
    if deleted.isEmpty then
      batches
    else
      var first = start
      batches.map { b =>
        val at = first
        first += b.numRows
        dropRows(b, deleted, at)
      }

  /** Iceberg's reserved field ID of the `_row_id` metadata column (row lineage) */
  private[cloud] val RowIdFieldId = Int.MaxValue - 107

  /** Iceberg's reserved field ID of the `_last_updated_sequence_number` metadata column */
  private[cloud] val LastUpdatedFieldId = Int.MaxValue - 108

  /** Whether a field ID is one Iceberg reserves for metadata columns */
  private[parquet] def isReservedId(id: Int): Boolean = id >= Int.MaxValue - 200

  /**
    * The values a row inherits when its file doesn't store its lineage (format version 3): the
    * file's first row ID, to which the row's position is added, and its data sequence number
    */
  private[cloud] case class Inherited(firstRowId: Option[Long], sequence: Option[Long])

  /**
    * The row lineage of some rows, aligned with them: the values and null flags of `_row_id` and
    * `_last_updated_sequence_number`
    */
  private[cloud] case class Lineage(
      rowIds: Array[Long],
      rowIdNulls: Array[Boolean],
      lastUpdated: Array[Long],
      lastUpdatedNulls: Array[Boolean]
  ):
    /** The row ID of the i-th row, or null when it has none */
    def rowId(i: Int): Any =
      if rowIdNulls(i) then
        null
      else
        rowIds(i)

  /**
    * The rows of one data file that a filter matched: their positions (sorted), the positions the
    * file's delete files already delete, the rows, and their row IDs (null where a row has none)
    */
  /** See [[ParquetDataset.readState]] */
  private[parquet] case class ReadState(
      deleted: IndexedSeq[Long],
      equalityDeletes: Seq[String],
      firstRowId: Option[Long]
  )

  private[parquet] case class MatchedRows[R](
      file: DatasetFile,
      positions: Array[Long],
      deleted: Array[Long],
      rows: IndexedSeq[R],
      rowIds: IndexedSeq[Any]
  )

  private[cloud] final val DefaultPartition = "__HIVE_DEFAULT_PARTITION__"

  /** Adds the file to an error's message, once */
  private[parquet] def fileError(file: DatasetFile, e: Throwable): Throwable =
    e match
      case pe: ParquetException if pe.getMessage != null && pe.getMessage.contains(file.path) =>
        pe
      case _: IllegalArgumentException =>
        e
      case _ =>
        ParquetException(s"Failed to read ${file.path}: ${e.getMessage}", e)

  // ---- Discovery ----

  /**
    * A listed file: its path or URI, size, path segments below the root, and whether a link to a
    * folder leads to it
    */
  private[cloud] case class Listed(
      path: String,
      size: Long,
      segments: Seq[String],
      behindLink: Boolean = false
  )

  private[cloud] def isObjectUri(root: String): Boolean = root.contains("://")

  /**
    * Whether local paths are Windows paths. Touches FileSystem first, which sets IOPath.isWindows
    */
  private[parquet] def isWindows: Boolean = !FileSystem.isBrowser && IOPath.isWindows

  /**
    * The root of an object prefix, with a trailing `/` so `events` doesn't also match `events_old`
    */
  private[cloud] def objectRoot(root: String): ObjectUri =
    val uri = ObjectUri.parse(root)
    if uri.key.isEmpty || uri.key.endsWith("/") then
      uri
    else
      uri.copy(key = s"${uri.key}/")

  private[parquet] def listObjects(store: ObjectStore, root: ObjectUri): Seq[Listed] = store
    .list(root, recursive = true)
    .flatMap(objectListed(root, _))

  private[parquet] def listObjectsAsync(store: ObjectStore, root: ObjectUri): Rx[Seq[Listed]] =
    store.listAsync(root, recursive = true).map(_.flatMap(objectListed(root, _)))

  /**
    * The listing up to the first page with a matching file, under a folder of the root, and whether
    * that is all of it
    */
  private[parquet] def listObjectsUntil(store: ObjectStore, root: ObjectUri, folder: String = "")(
      found: Listed => Boolean
  ): (Seq[Listed], Boolean) =
    val page =
      store.listUntil(root.copy(key = s"${root.key}${folder}"))(objectListed(root, _).exists(found))
    (page.entries.flatMap(objectListed(root, _)), page.nextToken.isEmpty)

  private[parquet] def listObjectsUntilAsync(
      store: ObjectStore,
      root: ObjectUri,
      folder: String = ""
  )(found: Listed => Boolean): Rx[(Seq[Listed], Boolean)] = store
    .listUntilAsync(root.copy(key = s"${root.key}${folder}"))(objectListed(root, _).exists(found))
    .map(page => (page.entries.flatMap(objectListed(root, _)), page.nextToken.isEmpty))

  private def objectListed(
      root: ObjectUri,
      info: wvlet.uni.cloud.storage.ObjectInfo
  ): Option[Listed] =
    val key = info.uri.key
    if info.isDirectory || key.endsWith("/") || !key.startsWith(root.key) then
      None
    else
      val uri = ObjectUri(root.bucket, key, root.scheme)
      Some(Listed(uri.toString, info.size, key.substring(root.key.length).split('/').toSeq))

  private[cloud] def listLocal(root: IOPath): Seq[Listed] =
    if FileSystem.isFile(root) then
      Seq(Listed(root.path, FileSystem.info(root).size, Seq(root.fileName)))
    else if !FileSystem.isDirectory(root) then
      Seq.empty
    else
      localFiles(root, behindLink = false, Nil).map { (f, behindLink) =>
        Listed(f.path.path, f.size, f.path.relativeTo(root).segments, behindLink)
      }

  /** None for a file that a writer deleted while its folder was listed */
  private def existingInfo(p: IOPath): Option[FileInfo] =
    try
      Some(FileSystem.info(p)).filter(_.exists)
    catch
      case _: NoSuchFileException =>
        None
      // On Windows, a file that is being deleted denies access
      case NonFatal(_) if !FileSystem.exists(p) =>
        None

  /**
    * The files under a folder, and whether each is behind a link to a folder or a Windows junction.
    * A link to a folder that contains the link is skipped: its files are in the dataset already.
    *
    * @param entered
    *   the real folders of the links that led here
    */
  private def localFiles(
      dir: IOPath,
      behindLink: Boolean,
      entered: List[String]
  ): Seq[(FileInfo, Boolean)] =
    // Not info for each file, which checks the access rights: several slow calls on Windows
    FileSystem
      .listInfo(dir)
      .flatMap { entry =>
        entry.fileType match
          case FileType.File =>
            Seq(entry -> behindLink)
          case FileType.Directory =>
            localFiles(entry.path, behindLink, entered)
          case _ if FileSystem.isFile(entry.path) =>
            existingInfo(entry.path).map(_ -> behindLink)
          case _ if FileSystem.isDirectory(entry.path) =>
            val target  = FileSystem.realPath(entry.path).path
            val folders = FileSystem.realPath(dir).path :: entered
            if folders.exists(CopyGuard.isWithin(_, target)) then
              Seq.empty
            else
              localFiles(entry.path, behindLink = true, folders)
          case _ =>
            Seq.empty
      }

  /** Builds the dataset from a listing: skip rules, sorting, and partition columns */
  private[parquet] def build(
      root: String,
      listed: Seq[Listed],
      options: ParquetDatasetOptions,
      store: Option[ObjectStore],
      ownsStore: Boolean,
      skipHidden: Boolean = true,
      source: String = "",
      metadata: Option[DatasetMetadata] = None
  ): ParquetDataset =
    val kept = listed
      .filter { l =>
        l.segments.nonEmpty &&
        (!skipHidden || !l.segments.exists(s => s.startsWith("_") || s.startsWith("."))) &&
        options.fileExtension.forall(ext => l.segments.last.endsWith(ext))
      }
      .distinctBy(_.path)
      .sortBy(_.path)
    if !options.hivePartitioning && options.partitionTypes.nonEmpty then
      throw IllegalArgumentException(
        s"withPartitionType names ${options
            .partitionTypes
            .keys
            .toSeq
            .sorted
            .mkString(", ")}, but withHivePartitioning(false) reads no partition columns"
      )
    if kept.isEmpty && metadata.exists(!_.rootHasData) then
      // A write without rows leaves only the root files: an empty dataset with the recorded schema
      val m =
        if options.hivePartitioning then
          metadata.get
        else
          metadata.get.copy(partitionTypes = VectorMap.empty)
      val unknown = options.partitionTypes.keySet -- m.partitionTypes.keySet
      if unknown.nonEmpty then
        throw IllegalArgumentException(
          s"withPartitionType names ${unknown
              .toSeq
              .sorted
              .mkString(", ")}, but the partition keys under ${root} are: ${m
              .partitionTypes
              .keys
              .mkString(", ")}"
        )
      val columns =
        m.partitionTypes
          .keys
          .zipWithIndex
          .map((k, i) =>
            partitionColumn(k, options.partitionTypes.getOrElse(k, m.partitionTypes(k)), i)
          )
          .toIndexedSeq
      return ParquetDataset(
        rootNameOf(root),
        IndexedSeq.empty,
        columns,
        store,
        ownsStore,
        options.prefetch,
        m.fields,
        strictSchema = options.strictSchema
      )
    end if
    if kept.isEmpty then
      val where =
        if source.nonEmpty then
          source
        else
          s"under ${root}"
      throw ParquetException(s"No Parquet files found ${where}")
    val withKeys = kept.map { l =>
      val parts = l
        .segments
        .init
        .filter(_ => options.hivePartitioning)
        .flatMap { s =>
          val eq = s.indexOf('=')
          if eq <= 0 then
            None
          else
            Some(unescape(s.substring(0, eq)) -> unescape(s.substring(eq + 1)))
        }
      (l, parts)
    }
    val (first, firstParts) = withKeys.head
    val keys                = firstParts.map(_._1)
    if keys.distinct.size != keys.size then
      throw ParquetException(s"${first.path} repeats a partition key: ${keys.mkString(", ")}")
    withKeys.foreach { (l, parts) =>
      if parts.map(_._1) != keys then
        throw ParquetException(
          s"Partition folders differ: ${first.path} has (${keys.mkString(", ")}), but ${l
              .path} has (${parts.map(_._1).mkString(", ")})"
        )
    }
    val unknown = options.partitionTypes.keySet -- keys
    if unknown.nonEmpty then
      throw IllegalArgumentException(
        s"withPartitionType names ${unknown
            .toSeq
            .sorted
            .mkString(", ")}, but the partition keys under ${root} are: ${keys.mkString(", ")}"
      )
    // Recorded types apply only when the recorded keys are the folder keys
    val recorded: Map[String, ParquetType.Primitive] =
      metadata.filter(_ => options.hivePartitioning) match
        case Some(m) if m.partitionTypes.keys.toSeq == keys =>
          m.partitionTypes
        case Some(m) =>
          logger.warn(
            s"Ignoring the partition types in ${rootNameOf(root)}${DatasetMetadata
                .CommonMetadata}: it lists (${m
                .partitionTypes
                .keys
                .mkString(", ")}), but the folders have (${keys.mkString(", ")})"
          )
          Map.empty
        case None =>
          Map.empty
    val columns =
      keys
        .zipWithIndex
        .map { (k, i) =>
          partitionColumn(
            k,
            options.partitionTypes.getOrElse(k, recorded.getOrElse(k, ParquetType.STRING)),
            i
          )
        }
        .toIndexedSeq
    val files =
      withKeys
        .map { (l, parts) =>
          DatasetFile(
            l.path,
            l.size,
            VectorMap.from(
              parts
                .zip(columns)
                .map { case ((k, v), c) =>
                  k -> parseValue(v, c, l.path)
                }
            )
          )
        }
        .toIndexedSeq
    ParquetDataset(
      rootNameOf(root),
      files,
      columns,
      store,
      ownsStore,
      options.prefetch,
      footerReader = options.footerReader,
      strictSchema = options.strictSchema
    )

  end build

  /**
    * The root with a trailing separator, `\` for a local Windows path, so file paths start with it
    */
  private def rootNameOf(root: String): String =
    if root.endsWith("/") || (isWindows && root.endsWith("\\")) then
      root
    else if isWindows && !isObjectUri(root) then
      s"${root}\\"
    else
      s"${root}/"

  /** A local file path in the platform form: Delta logs and globs use `/` even on Windows */
  private[cloud] def localPath(p: String): String =
    if isWindows then
      IOPath.parse(p).path
    else
      p

  private[parquet] def partitionColumn(
      key: String,
      t: ParquetType.Primitive,
      index: Int
  ): ParquetField.Primitive = ParquetField.Primitive(
    key,
    Repetition.OPTIONAL,
    t.physicalType,
    0,
    t.logicalType,
    Seq(key),
    1,
    0,
    index
  )

  // ---- Delta Lake tables ----

  /** Fails for options that only a root of plain Parquet files takes */
  private def checkTableOptions(root: String, options: ParquetDatasetOptions): Unit =
    val option =
      if !options.hivePartitioning then
        Some("withHivePartitioning(false)")
      else if options.strictSchema then
        Some("withStrictSchema(true)")
      else
        None
    option.foreach { o =>
      throw IllegalArgumentException(
        s"${o} reads plain Parquet files, but ${root} is a table, whose metadata gives its schema and partitions"
      )
    }

  /** Whether to read a plain root as a Delta table, from its listing */
  private[parquet] def isDelta(listed: Seq[Listed], options: ParquetDatasetOptions): Boolean =
    options.tableFormat match
      case ParquetTableFormat.Delta =>
        true
      case ParquetTableFormat.Files | ParquetTableFormat.Iceberg =>
        false
      case ParquetTableFormat.Auto =>
        DeltaLog.isTable(listed)

  /**
    * The folders above each of the trailing `key=value` folders of a path, nearest first. Any of
    * them may be the root of a Delta table with the partitions below it. None when the format says
    * how to read the root.
    */
  private def partitionedRoots(path: String, options: ParquetDatasetOptions): IndexedSeq[String] =
    if options.tableFormat == ParquetTableFormat.Auto then
      val parts      = path.split('/').toIndexedSeq
      val partitions = parts.reverseIterator.takeWhile(_.indexOf('=') > 0).size
      (1 to partitions).filter(_ < parts.size).map(parts.dropRight(_).mkString("", "/", "/"))
    else
      IndexedSeq.empty

  /**
    * Fails for a partition folder of a Delta table: its files may hold rows that the table removed,
    * and only the log at the table's root tells
    */
  private def refuseDeltaPartition(root: String, table: String): Nothing =
    throw ParquetException(
      s"${root} is a partition folder of the Delta table ${table}, whose log tells which of the folder's files are live. Read ${table} with a filter on the partition columns, or read every file of the folder with withTableFormat(ParquetTableFormat.Files)"
    )

  /** Checks a local folder before it is read as Parquet files */
  private[parquet] def checkNotInDelta(path: IOPath, options: ParquetDatasetOptions): Unit =
    val normalized =
      if isWindows then
        path.path.replace('\\', '/')
      else
        path.path
    val tables = partitionedRoots(normalized, options)
    if tables.nonEmpty && !FileSystem.isFile(path) then
      tables.foreach { table =>
        val log = IOPath.parse(table).resolve(DeltaLog.LogDir)
        if FileSystem.isDirectory(log) then
          val found =
            try
              FileSystem.list(log).nonEmpty
            catch
              case e: IOException =>
                warnUnchecked(path.path, log.path, e)
          if found then
            refuseDeltaPartition(path.path, table)
      }

  /** Checks a prefix before it is read as Parquet files */
  private[parquet] def checkNotInDelta(
      store: ObjectStore,
      uri: ObjectUri,
      options: ParquetDatasetOptions
  ): Unit = partitionedRoots(uri, options).foreach { table =>
    val log   = table.resolve(s"${DeltaLog.LogDir}/")
    val found =
      try
        listObjects(store, log).nonEmpty
      catch
        case e: CloudException =>
          warnUnchecked(uri.toString, log.toString, e)
    if found then
      refuseDeltaPartition(uri.toString, table.toString)
  }

  private[parquet] def checkNotInDeltaAsync(
      store: ObjectStore,
      uri: ObjectUri,
      options: ParquetDatasetOptions
  ): Rx[Unit] =
    partitionedRoots(uri, options).foldLeft(Rx.single(())) { (checked, table) =>
      val log = table.resolve(s"${DeltaLog.LogDir}/")
      checked
        .flatMap(_ =>
          listObjectsAsync(store, log)
            .map(_.nonEmpty)
            .recover { case e: CloudException =>
              warnUnchecked(uri.toString, log.toString, e)
            }
        )
        .map(found =>
          if found then
            refuseDeltaPartition(uri.toString, table.toString)
        )
    }

  private def partitionedRoots(
      uri: ObjectUri,
      options: ParquetDatasetOptions
  ): IndexedSeq[ObjectUri] =
    // A leading slash, so that a table at the bucket's root counts as a folder too
    partitionedRoots(s"/${uri.key}", options).map(key => uri.copy(key = key.stripPrefix("/")))

  // The user may have access to the folder alone
  private def warnUnchecked(root: String, log: String, e: Exception): Boolean =
    logger.warn(
      s"Reading every Parquet file under ${root}, without knowing whether it is part of a Delta table: listing ${log} failed: ${e
          .getMessage}"
    )
    false

  /** Fails for Delta-only options on a root read as files */
  private[parquet] def requireFiles(options: ParquetDatasetOptions, root: String): Unit =
    if options.tableFormat == ParquetTableFormat.Delta || options.version.isDefined then
      throw IllegalArgumentException(
        s"withTableFormat(Delta) and withVersion read a Delta table, so they need the table's root folder with a ${DeltaLog
            .LogDir}/ folder: ${root}"
      )
    if options.tableFormat == ParquetTableFormat.Iceberg || options.choosesSnapshot then
      throw IllegalArgumentException(
        s"withTableFormat(Iceberg), withSnapshotId, withSnapshotAsOf, and withSnapshotRef read an Iceberg table, so they need the table's root folder with a ${IcebergTable
            .MetadataDir}/ folder, or a metadata file: ${root}"
      )

  /** The log files to fetch for a Delta table, with the root listing or a `_delta_log/` listing */
  private[parquet] def deltaPlan(
      root: String,
      listed: Seq[Listed],
      options: ParquetDatasetOptions
  ): DeltaLog.LogPlan =
    if !DeltaLog.isTable(listed) then
      throw ParquetException(
        s"${rootNameOf(root)} is not a Delta table: it has no ${DeltaLog.LogDir}/ folder"
      )
    if options.choosesSnapshot then
      throw IllegalArgumentException(
        s"withSnapshotId, withSnapshotAsOf, and withSnapshotRef read an Iceberg table, but ${rootNameOf(
            root
          )} is a Delta table. Use withVersion"
      )
    DeltaLog.plan(rootNameOf(root), listed, options.version)

  /** A dataset of a Delta table's live rows at the planned version */
  private[parquet] def deltaDataset(
      root: String,
      log: DeltaLog.Fetched,
      options: ParquetDatasetOptions,
      store: Option[ObjectStore],
      ownsStore: Boolean
  ): ParquetDataset =
    val (deletes, build) = deltaTable(root, log, options, store, ownsStore)
    build(ParallelMap(deletes, options.prefetch)(fetchBytes(_, store)))

  private[parquet] def deltaDatasetAsync(
      root: String,
      log: DeltaLog.Fetched,
      options: ParquetDatasetOptions,
      store: ObjectStore,
      ownsStore: Boolean
  ): Rx[ParquetDataset] =
    val (deletes, build) = deltaTable(root, log, options, Some(store), ownsStore)
    fetchAllAsync(deletes, options.prefetch) { p =>
      store
        .getAsync(ObjectUri.parse(p))
        .recoverWith { case e: Exception =>
          Rx.exception(readFailure(p, e))
        }
    }.map(build)

  /** The deletion vector files a Delta table needs, and its dataset given their bytes */
  private def deltaTable(
      root: String,
      log: DeltaLog.Fetched,
      options: ParquetDatasetOptions,
      store: Option[ObjectStore],
      ownsStore: Boolean
  ): (IndexedSeq[String], IndexedSeq[Array[Byte]] => ParquetDataset) =
    val tableRoot = rootNameOf(root)
    checkTableOptions(tableRoot, options)
    val snapshot = DeltaLog.replay(tableRoot, log.plan, log.bytes)
    val fields   = DeltaLog.fields(snapshot.schema)
    val keys     = snapshot.partitionColumns
    val mapped   = DeltaColumns.of(snapshot.schema, snapshot.columnMapping)
    val unknown  = options.partitionTypes.keySet -- keys
    if unknown.nonEmpty then
      throw IllegalArgumentException(
        s"withPartitionType names ${unknown
            .toSeq
            .sorted
            .mkString(", ")}, but the partition columns of ${tableRoot} are: ${keys.mkString(", ")}"
      )
    val columns = keys
      .zipWithIndex
      .map { (k, i) =>
        val deltaType = fields.find(_._1 == k).map(_._2)
        val tpe       = options
          .partitionTypes
          .get(k)
          .orElse(deltaType.flatMap(DeltaLog.partitionType))
          .getOrElse(
            throw ParquetException(
              s"Partition column ${k} of ${tableRoot} has the Delta type ${deltaType
                  .map(_.toJSON)
                  .getOrElse(
                    "(missing)"
                  )}, which Uni reads only with withPartitionType(\"${k}\", ParquetType.STRING)"
            )
          )
        partitionColumn(k, tpe, i)
      }
    val resolved = snapshot.files.map(a => deltaFilePath(tableRoot, a.path, store) -> a)
    val deletes  = deltaDeletes(tableRoot, resolved, store)
    val files    = resolved
      .map { (path, a) =>
        DatasetFile(
          path,
          a.size,
          VectorMap.from(
            columns.map { c =>
              val key = mapped.root.byName.get(c.name).fold(c.name)(_.physicalName)
              val v   = a.partitionValues.getOrElse(key, null)
              c.name -> (
                if v == null then
                  null
                else
                  parseValue(v, c, path, "the type in the table schema")
              )
            }
          )
        )
      }
      .sortBy(_.path)
    // None for a type Uni has no Parquet type for: the columns are then those of the files, which
    // only a table without column mapping names as the table does
    val dataFields =
      try
        Some(
          ParquetSchema
            .fromColumns("schema", DeltaLog.columns(fields.filterNot(f => keys.contains(f._1))))
            .fields
        )
      catch
        // The conversion also refuses what Parquet files written by Uni can't hold, such as a map
        // with struct keys
        case _: ParquetException | _: IllegalArgumentException
            if files.nonEmpty && snapshot.columnMapping == DeltaColumns.Mode.None =>
          None
        case e: IllegalArgumentException =>
          throw ParquetException(s"Can't read the columns of ${tableRoot}: ${e.getMessage}", e)
    val stats = dataFields.map { fs =>
      DeltaStats(fs, mapped, resolved.flatMap((path, a) => a.stats.map(path -> _)).toMap)
    }
    (
      deletes.paths,
      bytes =>
        ParquetDataset(
          tableRoot,
          files,
          columns,
          store,
          ownsStore,
          options.prefetch,
          tableFields = dataFields.map(fs => schemaOf(fs ++ columns).fields),
          rowDeletes = deletes.positions(bytes),
          footerReader = options.footerReader,
          deltaColumns = Some(mapped),
          deltaStats = stats
        )
    )

  end deltaTable

  /** A schema of these fields, whose columns are numbered again in their order */
  private def schemaOf(fields: IndexedSeq[ParquetField]): ParquetSchema = ParquetSchema
    .fromElements(
      SchemaElements.of(
        ParquetSchema(
          ParquetField.Group("schema", Repetition.REQUIRED, None, Seq.empty, 0, 0, fields)
        )
      )
    )

  /** The deletion vectors of a Delta table's live files, given with their resolved paths */
  private def deltaDeletes(
      tableRoot: String,
      files: IndexedSeq[(String, DeltaLog.AddFile)],
      store: Option[ObjectStore]
  ): DeltaDeletionVector.Pending =
    val vectors = files.flatMap { (path, a) =>
      a.deletionVector.map(DeltaDeletionVector.DataFile(path, _, a.numRecords))
    }
    if vectors.nonEmpty then
      // Deletes are kept by resolved path, which different paths in the log may share
      val count = files.groupMapReduce(_._1)(_ => 1)(_ + _)
      vectors
        .find(v => count(v.path) > 1)
        .foreach { v =>
          throw ParquetException(
            s"The Delta table ${tableRoot} lists ${v
                .path} more than once, and one has a deletion vector"
          )
        }
    DeltaDeletionVector.plan(
      tableRoot,
      vectors,
      relative =
        p =>
          val path = s"${tableRoot}${checkedPath(tableRoot, p, p)}"
          if store.isDefined then
            path
          else
            localPath(path)
      ,
      absolute = deltaFilePath(tableRoot, _, store)
    )

  end deltaDeletes

  /** A data file's path or URI, from the relative or absolute URI that the log records */
  private def deltaFilePath(tableRoot: String, p: String, store: Option[ObjectStore]): String =
    val objects = store.isDefined
    if p.contains("://") || p.startsWith("file:") then
      def outside = ParquetException(
        s"The Delta table ${tableRoot} lists ${p}, which is not in the same ${
            if objects then
              "bucket"
            else
              "file system"
          }"
      )
      if objects then
        val normalized =
          if p.startsWith("s3a://") || p.startsWith("s3n://") then
            s"s3${p.substring(3)}"
          else
            azurePath(tableRoot, p, store).getOrElse(p)
        val uri =
          try
            ObjectUri.parse(normalized)
          catch
            case _: IllegalArgumentException =>
              throw outside
        val base = ObjectUri.parse(tableRoot)
        if uri.scheme != base.scheme || uri.bucket != base.bucket then
          throw outside
        uri.copy(key = checkedPath(tableRoot, p, unescape(uri.key))).toString
      else if p.startsWith("file:") then
        // On Windows, file:///C:/a gives /C:/a, which parses as C:\a
        localPath(
          checkedPath(tableRoot, p, unescape(localPathOfFileUri(p).getOrElse(throw outside)))
        )
      else
        throw outside
    else if p.startsWith("/") then
      throw ParquetException(s"The Delta table ${tableRoot} lists ${p}, which is not a URI")
    else if objects then
      s"${tableRoot}${checkedPath(tableRoot, p, unescape(p))}"
    else
      localPath(s"${tableRoot}${checkedPath(tableRoot, p, unescape(p))}")
    end if

  end deltaFilePath

  /**
    * An `abfss://container@account...` URI as the table's `az://container/...`, when `store` reads
    * that account. An `az://` URI names no account, so another account's file must not become one
    */
  private def azurePath(tableRoot: String, p: String, store: Option[ObjectStore]): Option[String] =
    store.map(CachedObjectStore.originOf) match
      case Some(azure: AzureObjectStore) =>
        VendedStorage
          .azureLocation(p)
          .filter(_.account.equalsIgnoreCase(azure.account))
          .map(l => s"${ObjectUri.parse(tableRoot).scheme}${l.root.stripPrefix("az")}")
      case _ =>
        None

  /**
    * `path` (decoded from `listed`, a path in table metadata) when it has no `.` or `..` segment.
    * Such a segment could leave the table root, or switch buckets behind a proxy that normalizes
    * dot segments of a path-style URL.
    */
  private[cloud] def checkedPath(table: String, listed: String, path: String): String =
    if hasDotSegment(path) then
      throw ParquetException(
        s"The table ${table} lists ${listed}, which has a '.' or '..' path segment"
      )
    path

  private[cloud] def hasDotSegment(path: String): Boolean = path
    .split("[/\\\\]", -1)
    .exists(s => s == "." || s == "..")

  /** The local path of a `file:/a/b`, `file:///a/b`, or `file://localhost/a/b` URI */
  private[cloud] def localPathOfFileUri(p: String): Option[String] =
    val rest = p.substring("file:".length)
    if rest.startsWith("///") then
      Some(rest.substring(2))
    else if rest.startsWith("//localhost/") then
      Some(rest.substring("//localhost".length))
    else if rest.startsWith("/") && !rest.startsWith("//") then
      Some(rest)
    else
      None

  /** Fetches log files: several at a time where threads exist */
  private[parquet] def fetchLog(
      plan: DeltaLog.LogPlan,
      store: Option[ObjectStore],
      prefetch: Int
  ): DeltaLog.Fetched =
    def fetch(files: Seq[Listed]): Seq[Array[Byte]] =
      ParallelMap(files.toIndexedSeq, prefetch) { l =>
        store match
          case Some(s) =>
            s.get(ObjectUri.parse(l.path))
          case None =>
            FileSystem.readBytes(IOPath.parse(l.path))
      }
    val bytes    = fetch(plan.files)
    val sidecars = DeltaLog.sidecars(plan, bytes)
    withSidecars(plan, bytes, sidecars, fetch(sidecars))

  private[parquet] def fetchLogAsync(
      plan: DeltaLog.LogPlan,
      store: ObjectStore,
      prefetch: Int
  ): Rx[DeltaLog.Fetched] =
    def fetch(files: Seq[Listed]): Rx[Seq[Array[Byte]]] =
      if files.isEmpty then
        Rx.single(Seq.empty)
      else
        RxParallel.parSequenceN(prefetch)(files.map(l => store.getAsync(ObjectUri.parse(l.path))))
    fetch(plan.files).flatMap { bytes =>
      val sidecars = DeltaLog.sidecars(plan, bytes)
      fetch(sidecars).map(withSidecars(plan, bytes, sidecars, _))
    }

  private def withSidecars(
      plan: DeltaLog.LogPlan,
      bytes: Seq[Array[Byte]],
      sidecars: Seq[Listed],
      sidecarBytes: Seq[Array[Byte]]
  ): DeltaLog.Fetched =
    val (checkpoint, commits) = bytes.splitAt(plan.checkpoint.size)
    DeltaLog.Fetched(
      plan.copy(checkpoint = plan.checkpoint ++ sidecars),
      checkpoint ++ sidecarBytes ++ commits
    )

  private[parquet] def underLog(listed: Seq[Listed]): Seq[Listed] = under(DeltaLog.LogDir, listed)

  /** A listing of `dir/` below a root, as root-relative segments */
  private[parquet] def under(dir: String, listed: Seq[Listed]): Seq[Listed] = listed.map(l =>
    l.copy(segments = dir +: l.segments)
  )

  // ---- Apache Iceberg tables ----

  /** Whether to read a plain root as an Iceberg table, from its listing (after Delta detection) */
  private[parquet] def isIceberg(listed: Seq[Listed], options: ParquetDatasetOptions): Boolean =
    options.tableFormat match
      case ParquetTableFormat.Iceberg =>
        true
      case ParquetTableFormat.Files | ParquetTableFormat.Delta =>
        false
      case ParquetTableFormat.Auto =>
        IcebergTable.isTable(listed)

  /** Whether a root names one Iceberg metadata file, read as that table version */
  private[parquet] def isIcebergMetadataFile(
      root: String,
      options: ParquetDatasetOptions
  ): Boolean =
    IcebergTable.isMetadataFile(root) && (
      options.tableFormat == ParquetTableFormat.Auto ||
        options.tableFormat == ParquetTableFormat.Iceberg
    )

  private def checkIcebergOptions(root: String, options: ParquetDatasetOptions): Unit =
    checkTableOptions(root, options)
    if options.version.isDefined then
      throw IllegalArgumentException(
        s"withVersion reads a Delta table, but ${root} is an Iceberg table. Use withSnapshotId"
      )
    if options.partitionTypes.nonEmpty then
      throw IllegalArgumentException(
        s"withPartitionType doesn't apply to the Iceberg table ${root}: its schema gives the partition types"
      )

  /** The steps that read an Iceberg table from its root listing */
  private[parquet] def icebergFromListing(
      root: String,
      listed: Seq[Listed],
      options: ParquetDatasetOptions,
      objects: Boolean
  ): IcebergTable.Step =
    val tableRoot = rootNameOf(root)
    checkIcebergOptions(tableRoot, options)
    if !IcebergTable.isTable(listed) then
      throw ParquetException(
        s"${tableRoot} is not an Iceberg table: it has no ${IcebergTable
            .MetadataDir}/*.metadata.json"
      )
    IcebergTable.fromListing(tableRoot, listed, options.snapshotChoice, objects)

  /** The steps that read an Iceberg table from one of its metadata files */
  private[parquet] def icebergFromMetadataFile(
      path: String,
      options: ParquetDatasetOptions,
      objects: Boolean
  ): IcebergTable.Step =
    val tableRoot = IcebergTable
      .rootOfMetadataFile(path)
      .getOrElse(path.substring(0, IcebergTable.lastSeparator(path) + 1))
    checkIcebergOptions(tableRoot, options)
    IcebergTable.fromMetadataFile(tableRoot, path, options.snapshotChoice, objects)

  /** Runs the steps of an Iceberg read, fetching several files at a time where threads exist */
  private[parquet] def runIceberg(
      step: IcebergTable.Step,
      store: Option[ObjectStore],
      prefetch: Int
  ): IcebergTable.Resolved =
    var s = step
    while true do
      s match
        case IcebergTable.Step.Done(t) =>
          return t
        case IcebergTable.Step.Fetch(paths, next) =>
          s = next(ParallelMap(paths, prefetch)(p => fetchBytes(p, store)))
        case IcebergTable.Step.FetchHint(path, next) =>
          s = next(fetchHint(path, store))
        case IcebergTable.Step.ListMetadata(tableRoot, next) =>
          val dir    = s"${tableRoot}${IcebergTable.MetadataDir}"
          val listed =
            store match
              case Some(os) =>
                listObjects(os, objectRoot(dir))
              case None =>
                listLocal(IOPath.parse(dir))
          s = next(under(IcebergTable.MetadataDir, listed))
    throw IllegalStateException("unreachable")

  /**
    * Runs the steps asynchronously. Files are fetched in batches, each after a timer hop, so a
    * snapshot with many manifests on a store that completes at once doesn't grow the stack.
    */
  private[parquet] def runIcebergAsync(
      step: IcebergTable.Step,
      store: ObjectStore,
      prefetch: Int
  ): Rx[IcebergTable.Resolved] =
    step match
      case IcebergTable.Step.Done(t) =>
        Rx.single(t)
      case IcebergTable.Step.Fetch(paths, next) =>
        fetchAllAsync(paths, prefetch)(p => store.getAsync(ObjectUri.parse(p))).flatMap(bytes =>
          runIcebergAsync(next(bytes), store, prefetch)
        )
      case IcebergTable.Step.FetchHint(path, next) =>
        store
          .getAsync(ObjectUri.parse(path))
          .map(Option(_))
          .recover {
            case e if isNotFound(e) =>
              None
          }
          .flatMap(bytes => runIcebergAsync(next(bytes), store, prefetch))
      case IcebergTable.Step.ListMetadata(tableRoot, next) =>
        listObjectsAsync(store, objectRoot(s"${tableRoot}${IcebergTable.MetadataDir}")).flatMap(
          listed => runIcebergAsync(next(under(IcebergTable.MetadataDir, listed)), store, prefetch)
        )

  /** Fetches files in batches, each after a timer hop, as [[runIcebergAsync]] describes */
  private def fetchAllAsync(paths: IndexedSeq[String], prefetch: Int)(
      fetch: String => Rx[Array[Byte]]
  ): Rx[Vector[Array[Byte]]] =
    def loop(batches: List[IndexedSeq[String]], acc: Vector[Array[Byte]]): Rx[Vector[Array[Byte]]] =
      batches match
        case Nil =>
          Rx.single(acc)
        case batch :: rest =>
          Rx.delay(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .flatMap(_ => RxParallel.parSequenceN(prefetch)(batch.map(fetch)))
            .flatMap(bytes => loop(rest, acc ++ bytes))
    loop(paths.grouped(FetchBatch).toList, Vector.empty)

  private val FetchBatch = 64

  private def fetchBytes(path: String, store: Option[ObjectStore]): Array[Byte] =
    try
      store match
        case Some(s) =>
          s.get(ObjectUri.parse(path))
        case None =>
          FileSystem.readBytes(IOPath.parse(path))
    catch
      case e: ParquetException =>
        throw e
      case e: Exception =>
        throw readFailure(path, e)

  /**
    * The bytes of a version hint, or None when it is gone. A local one may also be unreadable for a
    * moment, while a writer on Windows replaces it
    */
  private def fetchHint(path: String, store: Option[ObjectStore]): Option[Array[Byte]] =
    try
      Some(fetchBytes(path, store))
    catch
      case e: ParquetException if store.isEmpty || isNotFound(e.getCause) =>
        None

  private def isNotFound(e: Throwable): Boolean =
    e match
      case s: StorageException =>
        s.isNotFound
      case _ =>
        false

  private def readFailure(path: String, e: Exception): ParquetException = ParquetException(
    s"Failed to read ${path}: ${e.getMessage}",
    e
  )

  /** A dataset of an Iceberg table's live files at the chosen snapshot */
  private[parquet] def icebergDataset(
      table: IcebergTable.Resolved,
      options: ParquetDatasetOptions,
      store: Option[ObjectStore],
      ownsStore: Boolean
  ): ParquetDataset =
    val columns = table
      .partitionColumns
      .zipWithIndex
      .map { case ((k, t), i) =>
        partitionColumn(k, t, i)
      }
    val files = table
      .files
      .map(f =>
        DatasetFile(
          f.path,
          f.size,
          VectorMap.from(columns.map(c => c.name -> f.partitions.getOrElse(c.name, null))),
          f.stats,
          f.buckets
        )
      )
    val fields = ParquetSchema.fromColumns("schema", table.columns).fields
    ParquetDataset(
      table.root,
      files,
      columns,
      store,
      ownsStore,
      options.prefetch,
      tableFields = Some(fields),
      requiredInFiles = table.requiredInFiles,
      fieldIds = table.fieldIds,
      tableProperties = table.properties,
      columnDefaults = table.defaults,
      rowDeletes = table.deletes,
      equalityDeletes = table.equalityDeletes,
      firstRowIds = table.files.flatMap(f => f.firstRowId.map(f.path -> _)).toMap,
      bucketCounts = table.bucketCounts,
      footerReader = options.footerReader,
      snapshotId = table.snapshotId
    )

  end icebergDataset

  // ---- _common_metadata ----

  /** The `_common_metadata` file directly under the root, from a listing that includes `_` files */
  private[parquet] def metadataListed(
      listed: Seq[Listed],
      options: ParquetDatasetOptions
  ): Option[Listed] =
    if options.readCommonMetadata then
      listed.find(_.segments == Seq(DatasetMetadata.CommonMetadata))
    else
      None

  private[parquet] def readMetadata(
      listed: Seq[Listed],
      options: ParquetDatasetOptions,
      store: Option[ObjectStore]
  ): Option[DatasetMetadata] = metadataListed(listed, options).flatMap { l =>
    val bytes =
      store match
        case Some(s) =>
          s.get(ObjectUri.parse(l.path))
        case None =>
          FileSystem.readBytes(IOPath.parse(l.path))
    DatasetMetadata.parse(bytes, l.path).map(_.copy(rootHasData = hasDataFiles(listed)))
  }

  private def hasDataFiles(listed: Seq[Listed]): Boolean = listed.exists(l =>
    l.segments.nonEmpty && !l.segments.exists(s => s.startsWith("_") || s.startsWith("."))
  )

  private[parquet] def readMetadataAsync(
      listed: Seq[Listed],
      options: ParquetDatasetOptions,
      store: ObjectStore
  ): Rx[Option[DatasetMetadata]] =
    metadataListed(listed, options) match
      case Some(l) =>
        store
          .getAsync(ObjectUri.parse(l.path))
          .map(b =>
            DatasetMetadata.parse(b, l.path).map(_.copy(rootHasData = hasDataFiles(listed)))
          )
      case None =>
        Rx.single(None)

  // ---- Glob patterns and file lists ----

  private val GlobChars   = "*?[{"
  private val RegexSyntax = "\\^$.|?*+()[]{}"

  /**
    * Splits a glob pattern into the root to list (up to the last `/` before the first unescaped
    * glob character) and the pattern for the paths below it. None when there is no glob character.
    * With `windowsPath`, a root without `/` can still name a drive: `C:*.parquet` lists `C:`, the
    * current folder of that drive.
    */
  private[parquet] def splitGlob(
      pattern: String,
      windowsPath: Boolean = false
  ): Option[(String, String)] =
    var i     = 0
    var first = -1
    while first < 0 && i < pattern.length do
      val c = pattern.charAt(i)
      if c == '\\' then
        i += 2
      else
        if GlobChars.indexOf(c) >= 0 then
          first = i
        i += 1
    if first < 0 then
      None
    else
      val slash    = pattern.lastIndexOf('/', first)
      val hasDrive =
        windowsPath && first >= 2 && pattern.charAt(1) == ':' && pattern.charAt(0).isLetter
      val cut =
        if slash < 0 && hasDrive then
          1
        else
          slash
      val base = pattern.substring(0, cut + 1)
      if isObjectUri(pattern) && !base.substring(base.indexOf("://") + 3).contains('/') then
        throw IllegalArgumentException(
          s"A glob pattern can't be in the bucket name: ${pattern}. List each bucket separately"
        )
      // The base is listed as is, so its escapes are removed
      Some((base.replaceAll("\\\\(.)", "$1"), pattern.substring(cut + 1).stripSuffix("/")))

  end splitGlob

  /**
    * A matcher for paths below a glob root: `*` and `?` match within one segment, `[...]` is a set
    * (`[!...]` negated), `{a,b}` alternatives, `**` any number of segments, and `\` escapes the
    * next character. A path matches when the pattern matches it or one of its parent folders, so
    * `dt=2026-11-*` keeps every file below the matching folders.
    */
  private[parquet] def globMatcher(pattern: String): Seq[String] => Boolean =
    val regex = java.util.regex.Pattern.compile(globRegex(pattern))
    segments =>
      var n     = segments.length
      var found = false
      while !found && n > 0 do
        found = regex.matcher(segments.take(n).mkString("/")).matches()
        n -= 1
      found

  private def globRegex(p: String): String =
    val sb     = StringBuilder()
    var i      = 0
    var braces = 0
    // Escape only regex syntax characters: other escapes such as `\=` are invalid in the unicode
    // mode of JavaScript regexes, which Scala.js may use
    def quote(c: Char): Unit =
      if RegexSyntax.indexOf(c) >= 0 then
        sb.append('\\')
      sb.append(c)
    while i < p.length do
      val c = p.charAt(i)
      c match
        case '\\' if i + 1 < p.length =>
          quote(p.charAt(i + 1))
          i += 1
        case '*' if i + 1 < p.length && p.charAt(i + 1) == '*' =>
          if i + 2 < p.length && p.charAt(i + 2) == '/' then
            // `**/` matches zero or more whole folders
            sb.append("(?:[^/]+/)*")
            i += 2
          else
            sb.append(".*")
            i += 1
        case '*' =>
          sb.append("[^/]*")
        case '?' =>
          sb.append("[^/]")
        case '[' =>
          val end = p.indexOf(']', i + 2)
          if end < 0 then
            quote(c)
          else
            val body = p.substring(i + 1, end)
            // A set matches one character within a folder name, never `/`
            sb.append('[')
            val set =
              if body.startsWith("!") || body.startsWith("^") then
                sb.append("^/")
                body.substring(1)
              else
                body.filterNot(_ == '/')
            set.foreach { ch =>
              if "\\]^[".indexOf(ch) >= 0 then
                sb.append('\\')
              sb.append(ch)
            }
            sb.append(']')
            i = end
        case '{' =>
          braces += 1
          sb.append("(?:")
        case '}' if braces > 0 =>
          braces -= 1
          sb.append(')')
        case ',' if braces > 0 =>
          sb.append('|')
        case other =>
          quote(other)
      end match
      i += 1
    end while
    if braces > 0 then
      throw IllegalArgumentException(s"Unclosed { in the pattern ${p}")
    sb.result()

  end globRegex

  /** Listed entries for an explicit list of local files, relative to their common parent */
  private[parquet] def listedLocalFiles(paths: Seq[IOPath]): (IOPath, Seq[Listed]) =
    val parent = commonParent(paths.map(_.segments))
    val root   = IOPath(parent, isAbsolute = true)
    val listed = paths.map { p =>
      if !FileSystem.isFile(p) then
        throw ParquetException(s"No such file: ${p.path}")
      Listed(p.path, FileSystem.info(p).size, p.segments.drop(parent.size))
    }
    (root, listed)

  /**
    * Listed entries for an explicit list of objects in one bucket, relative to their common parent.
    * No request is made, so sizes are -1.
    */
  private[parquet] def listedObjects(uris: Seq[ObjectUri]): (ObjectUri, Seq[Listed]) =
    val first = uris.head
    uris
      .find(u => u.scheme != first.scheme || u.bucket != first.bucket)
      .foreach { u =>
        throw IllegalArgumentException(
          s"Every file of a dataset must be in one bucket, but the list has ${first} and ${u}"
        )
      }
    val keys   = uris.map(_.key.split('/').toSeq)
    val parent = commonParent(keys)
    val root   = ObjectUri(first.bucket, parent.map(s => s"${s}/").mkString, first.scheme)
    (root, uris.zip(keys).map((u, k) => Listed(u.toString, -1L, k.drop(parent.size))))

  /** The longest common folder of the paths, given as segments ending with the file name */
  private def commonParent(paths: Seq[Seq[String]]): Seq[String] = paths
    .map(_.init)
    .reduce { (a, b) =>
      a.zip(b).takeWhile((x, y) => x == y).map(_._1)
    }

  /** Decodes the `%XX` escapes Hive and Spark write in partition folder names */
  private[cloud] def unescape(s: String): String =
    if !s.contains('%') then
      s
    else
      val out = java.io.ByteArrayOutputStream()
      var i   = 0
      while i < s.length do
        val c = s.charAt(i)
        if c == '%' && i + 2 < s.length && isHex(s.charAt(i + 1)) && isHex(s.charAt(i + 2)) then
          out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16))
          i += 3
        else
          val bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8)
          out.write(bytes, 0, bytes.length)
          i += 1
      String(out.toByteArray, StandardCharsets.UTF_8)

  private def isHex(c: Char): Boolean = Character.digit(c, 16) >= 0

  private def parseValue(
      v: String,
      c: ParquetField.Primitive,
      path: String,
      typeSource: String = "the type set with withPartitionType"
  ): Any =
    if v == DefaultPartition then
      null
    else
      def fail(tpe: String) =
        throw ParquetException(s"Partition ${c.name}=${v} in ${path} is not ${tpe}, ${typeSource}")
      partitionKind(c) match
        case Kind.Str =>
          v
        case Kind.I32 =>
          v.toIntOption.getOrElse(fail("an INT32"))
        case Kind.I64 =>
          v.toLongOption.getOrElse(fail("an INT64"))
        case Kind.Date =>
          try
            LocalDate.parse(v)
          catch
            case _: java.time.DateTimeException =>
              fail("a DATE (yyyy-MM-dd)")
        case Kind.Time(unit) =>
          def notTime = fail(s"a TIME in ${unit} (hh:mm[:ss[.fraction]])")
          try
            val t = PrimitiveWeaver.parseLocalTime(v)
            if t.toNanoOfDay % LogicalValues.nanosPerUnit(unit) != 0 then
              notTime
            t
          catch
            case _: java.time.DateTimeException =>
              notTime

  private enum Kind:
    case Str,
      I32,
      I64,
      Date

    case Time(unit: TimeUnit)

  private def partitionKind(c: ParquetField.Primitive): Kind =
    (c.physicalType, c.logicalType) match
      case (PhysicalType.INT32, Some(LogicalType.Date)) =>
        Kind.Date
      case (_, Some(LogicalType.Time(_, unit))) =>
        Kind.Time(unit)
      case (PhysicalType.INT32, _) =>
        Kind.I32
      case (PhysicalType.INT64, _) =>
        Kind.I64
      case _ =>
        Kind.Str

  // ---- Partition pruning ----

  /**
    * Evaluates the partition columns of a filter against one file's values. Left is the filter's
    * exact answer; Right is what is left to check against row group statistics.
    */
  private[parquet] def simplify(
      f: ParquetFilter,
      values: Map[String, Any],
      columns: Map[String, ParquetField.Primitive]
  ): Either[Boolean, ParquetFilter] = simplifyNormalized(
    ParquetFilter.normalize(f),
    values,
    columns
  )

  private def simplifyNormalized(
      f: ParquetFilter,
      values: Map[String, Any],
      columns: Map[String, ParquetField.Primitive]
  ): Either[Boolean, ParquetFilter] =
    import ParquetFilter.*
    f match
      case And(a, b) =>
        (simplifyNormalized(a, values, columns), simplifyNormalized(b, values, columns)) match
          case (Left(false), _) | (_, Left(false)) =>
            Left(false)
          case (Left(true), x) =>
            x
          case (x, Left(true)) =>
            x
          case (Right(x), Right(y)) =>
            Right(And(x, y))
      case Or(a, b) =>
        (simplifyNormalized(a, values, columns), simplifyNormalized(b, values, columns)) match
          case (Left(true), _) | (_, Left(true)) =>
            Left(true)
          case (Left(false), x) =>
            x
          case (x, Left(false)) =>
            x
          case (Right(x), Right(y)) =>
            Right(Or(x, y))
      case IsNull(c) if columns.contains(c) =>
        Left(values(c) == null)
      case IsNotNull(c) if columns.contains(c) =>
        Left(values(c) != null)
      case Compare(c, op, v) if columns.contains(c) =>
        val lit = literal(columns(c), v)
        values(c) match
          case null =>
            // As in SQL, a comparison with null is never true
            Left(false)
          case pv =>
            val cmp =
              (pv, lit) match
                case (a: String, b: String) =>
                  // UTF-8 byte order, as string columns compare
                  compareStrings(a, b)
                case (a: Int, b: Long) =>
                  a.toLong.compareTo(b)
                case (a: Long, b: Long) =>
                  a.compareTo(b)
                case (a: LocalDate, b: LocalDate) =>
                  a.compareTo(b)
                case (a: LocalTime, b: LocalTime) =>
                  a.compareTo(b)
                case _ =>
                  throw IllegalStateException(s"Cannot compare ${pv} with ${lit}")
            Left(
              op match
                case Op.Eq =>
                  cmp == 0
                case Op.Lt =>
                  cmp < 0
                case Op.LtEq =>
                  cmp <= 0
                case Op.Gt =>
                  cmp > 0
                case Op.GtEq =>
                  cmp >= 0
            )
        end match
      case In(c, set) if columns.contains(c) =>
        if set == null then
          throw IllegalArgumentException(s"Column ${c} is tested against a null set")
        membershipOrder(columns(c)).fold(msg => throw IllegalArgumentException(msg), identity)
        values(c) match
          case null =>
            Left(false)
          case i: Int =>
            Left(set.contains(i.toLong))
          case l: Long =>
            Left(set.contains(l))
          case d: LocalDate =>
            Left(set.contains(d.toEpochDay))
          case pv =>
            throw IllegalStateException(s"Cannot test ${pv} for set membership")
      case OneOf(c, literals) if columns.contains(c) =>
        if literals == null then
          throw IllegalArgumentException(s"Column ${c} is tested against null")
        // Checks every literal, not only those up to the first match
        Left(
          literals
            .map(v => simplifyNormalized(Compare(c, Op.Eq, v), values, columns))
            .contains(Left(true))
        )
      case Not(leaf) =>
        simplifyNormalized(leaf, values, columns) match
          case Left(matched) =>
            // A comparison with null is unknown, and so is its negation
            Left(!matched && leaf.columnNames.forall(values(_) != null))
          case Right(_) =>
            Right(f)
      case other =>
        Right(other)

    end match

  end simplifyNormalized

  /** A filter literal as the partition column's type, when the conversion is lossless */
  private def literal(c: ParquetField.Primitive, v: Any): Any =
    def fail(tpe: String) =
      throw IllegalArgumentException(
        s"Partition column ${c.name} is ${tpe}, so it can't be compared with ${v} (${
            if v == null then
              "null"
            else
              v.getClass.getSimpleName
          }). ${
            if tpe == "STRING" then
              "Compare it with a String, or set its type with ParquetDatasetOptions.withPartitionType."
            else
              s"Compare it with a ${tpe} value."
          }"
      )
    partitionKind(c) match
      case Kind.Str =>
        v match
          case s: String =>
            s
          case _ =>
            fail("STRING")
      case Kind.I32 | Kind.I64 =>
        val tpe =
          if partitionKind(c) == Kind.I32 then
            "INT32"
          else
            "INT64"
        v match
          case i: Int =>
            i.toLong
          case l: Long =>
            l
          case s: Short =>
            s.toLong
          case b: Byte =>
            b.toLong
          case s: String =>
            s.toLongOption.getOrElse(fail(tpe))
          case _ =>
            fail(tpe)
      case Kind.Date =>
        v match
          case d: LocalDate =>
            d
          case s: String =>
            try
              LocalDate.parse(s)
            catch
              case _: java.time.DateTimeException =>
                fail("DATE")
          case _ =>
            fail("DATE")
      case Kind.Time(_) =>
        v match
          case t: LocalTime =>
            t
          case s: String =>
            try
              PrimitiveWeaver.parseLocalTime(s)
            catch
              case _: java.time.DateTimeException =>
                fail("TIME")
          case _ =>
            fail("TIME")
    end match

  end literal

  // ---- Type widening ----

  /**
    * Numeric column kinds that widen losslessly: small signed ints to INT64 or DOUBLE, FLOAT to
    * DOUBLE
    */
  private enum Num:
    case SignedInt(bits: Int)
    case Int64
    case Float32
    case Float64

  private def numKind(f: ParquetField): Option[Num] =
    f match
      case p: ParquetField.Primitive =>
        (p.physicalType, p.logicalType) match
          case (PhysicalType.INT32, None) =>
            Some(Num.SignedInt(32))
          case (PhysicalType.INT32, Some(LogicalType.Integer(bits, true))) =>
            Some(Num.SignedInt(bits))
          case (PhysicalType.INT64, None | Some(LogicalType.Integer(64, true))) =>
            Some(Num.Int64)
          case (PhysicalType.FLOAT, None) =>
            Some(Num.Float32)
          case (PhysicalType.DOUBLE, None) =>
            Some(Num.Float64)
          case _ =>
            None
      case _ =>
        None

  /** Whether a column of kind `from` reads losslessly as kind `to` */
  private def widensTo(from: Num, to: Num): Boolean =
    (from, to) match
      case (Num.SignedInt(a), Num.SignedInt(b)) =>
        a <= b
      case (Num.SignedInt(_), Num.Int64 | Num.Float64) =>
        true
      case (Num.Float32, Num.Float64) =>
        true
      case (a, b) =>
        a == b

  /** The precision and scale of a decimal column */
  private def decimalOf(p: ParquetField.Primitive): Option[(Int, Int)] = p
    .logicalType
    .collect { case LogicalType.Decimal(scale, precision) =>
      (precision, scale)
    }

  private def isInteger(t: PhysicalType): Boolean =
    t == PhysicalType.INT32 || t == PhysicalType.INT64

  /**
    * `p` in the type that holds the values of both decimals: the larger precision, stored as an
    * integer when both are and it fits. None when either isn't a decimal, or the scales differ
    */
  private def widerDecimal(
      p: ParquetField.Primitive,
      q: ParquetField.Primitive
  ): Option[ParquetField.Primitive] =
    (decimalOf(p), decimalOf(q)) match
      case (Some((p1, s1)), Some((p2, s2))) if s1 == s2 =>
        val precision     = math.max(p1, p2)
        val stored        = Seq(p, q).map(_.physicalType)
        val (tpe, length) =
          if precision <= 18 && stored.forall(isInteger) then
            if precision > 9 || stored.contains(PhysicalType.INT64) then
              (PhysicalType.INT64, 0)
            else
              (PhysicalType.INT32, 0)
          else
            (
              PhysicalType.FIXED_LEN_BYTE_ARRAY,
              Seq(ParquetType.decimalBytes(precision), p.typeLength, q.typeLength).max
            )
        Some(
          p.copy(
            physicalType = tpe,
            typeLength = length,
            logicalType = Some(LogicalType.Decimal(s1, precision))
          )
        )
      case _ =>
        None

  /**
    * The dataset type of a column that two files store as `a` (the union so far) and `b` (the file
    * at `bFile`), as Spark's `mergeSchema` and DuckDB's `union_by_name` combine them:
    *
    *   - Primitives must match or widen losslessly (see [[widensTo]]). Decimals of the same scale
    *     widen to the larger precision.
    *   - Struct fields union by name in first-seen order. A field some files lack becomes OPTIONAL
    *     and reads as null there (or as an empty list when it is REPEATED).
    *   - Lists merge their elements and maps their keys and values, matched by position, so the
    *     names writers give the wrapper groups (`list.element`, `list.item`, `bag.array`) don't
    *     matter. When files mix the 3-level and legacy 2-level list layouts, the dataset uses the
    *     3-level one.
    *   - REQUIRED and OPTIONAL merge to OPTIONAL; REPEATED must match.
    *
    * Throws when the types don't merge, naming the nested path and the file behind each type.
    */
  private[parquet] def mergeField(
      a: ParquetField,
      b: ParquetField,
      path: String,
      bFile: String,
      origins: scala.collection.mutable.Map[String, String]
  ): ParquetField =
    def fail(): Nothing =
      // The longest recorded prefix of the path names the file behind a's type
      val aFile = Iterator
        .iterate(path)(p => p.substring(0, math.max(p.lastIndexOf('.'), 0)))
        .takeWhile(_.nonEmpty)
        .flatMap(origins.get)
        .nextOption()
        .getOrElse("an earlier file")
      def desc(f: ParquetField): String =
        if f.isRepeated then
          s"repeated ${describe(f)}"
        else
          describe(f)
      throw ParquetException(
        s"Column ${path} has different types in ${aFile} (${desc(a)}) and ${bFile} (${desc(b)})"
      )

    if a.isRepeated != b.isRepeated then
      fail()
    val rep =
      if a.isRepeated then
        Repetition.REPEATED
      else if a.isOptional || b.isOptional then
        Repetition.OPTIONAL
      else
        Repetition.REQUIRED
    def merge(x: ParquetField, y: ParquetField, name: String): ParquetField = mergeField(
      x,
      y,
      s"${path}.${name}",
      bFile,
      origins
    )

    (a, b) match
      case (g: ParquetField.Group, h: ParquetField.Group) if isVariant(g) && isVariant(h) =>
        // Each file shreds a variant its own way; reads decode every layout to the same values
        g.copy(repetition = rep)
      case (p: ParquetField.Primitive, q: ParquetField.Primitive) =>
        if p.physicalType == q.physicalType && p.typeLength == q.typeLength &&
          p.logicalType == q.logicalType
        then
          p.copy(repetition = rep)
        else
          (numKind(p), numKind(q)) match
            case (Some(x), Some(y)) if widensTo(x, y) =>
              origins(path) = bFile
              q.copy(name = p.name, repetition = rep)
            case (Some(x), Some(y)) if widensTo(y, x) =>
              p.copy(repetition = rep)
            case _ =>
              val wide = widerDecimal(p, q).getOrElse(fail())
              if wide.logicalType != p.logicalType then
                origins(path) = bFile
              wide.copy(repetition = rep)
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isList(g) && Assembly.isList(h) =>
        val (ga, gb) = (g.children(0), h.children(0))
        val (a3, b3) = (isThreeLevel(g), isThreeLevel(h))
        val ea       = listElement(g)
        val eb       = listElement(h)
        val wide     =
          if a3 == b3 then
            merge(ea, eb, "element")
          else
            // A 2-level element is the repeated group itself: a required element in 3-level terms
            merge(asElement(ea, a3), asElement(eb, b3), "element")
        val (frame, e) =
          if a3 || !b3 then
            (g, ea)
          else
            (h.copy(name = g.name), eb)
        val body =
          if a3 || b3 then
            frame
              .children(0)
              .asInstanceOf[ParquetField.Group]
              .copy(children = IndexedSeq(withName(wide, e.name)))
          else
            withName(wide, ga.name)
        frame.copy(repetition = rep, children = IndexedSeq(body))
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isMap(g) && Assembly.isMap(h) =>
        val kv = g.children(0).asInstanceOf[ParquetField.Group]
        val lv = h.children(0).asInstanceOf[ParquetField.Group]
        val k  = merge(kv.children(0), lv.children(0), "key")
        val v  = merge(kv.children(1), lv.children(1), "value")
        g.copy(
          repetition = rep,
          children = IndexedSeq(
            kv.copy(children =
              IndexedSeq(withName(k, kv.children(0).name), withName(v, kv.children(1).name))
            )
          )
        )
      case (g: ParquetField.Group, h: ParquetField.Group)
          if !isCollection(g) && !isCollection(h) && g.logicalType == h.logicalType =>
        val byName = h.children.map(c => c.name -> c).toMap
        val shared = g
          .children
          .map { c =>
            byName.get(c.name) match
              case Some(d) =>
                merge(c, d, c.name)
              case None =>
                missingField(c)
          }
        val existing = g.children.map(_.name).toSet
        val added    = h
          .children
          .filterNot(c => existing.contains(c.name))
          .map { c =>
            origins(s"${path}.${c.name}") = bFile
            missingField(c)
          }
        g.copy(repetition = rep, children = shared ++ added)
      case _ =>
        fail()
    end match

  end mergeField

  /**
    * A file's field as its table declares it: structs have exactly the table's fields, in the
    * table's order, so fields the table dropped are hidden and ones the file lacks read as null,
    * and a primitive the table widened after the file was written (int to long, float to double, a
    * decimal to a larger precision) has the wide type, so a later write binds to it. Types that
    * don't fit stay as the file's.
    */
  private def asTable(f: ParquetField, t: ParquetField): ParquetField =
    (f, t) match
      case (p: ParquetField.Primitive, q: ParquetField.Primitive) =>
        (numKind(p), numKind(q)) match
          case (Some(x), Some(y)) if x != y && widensTo(x, y) =>
            p.copy(
              physicalType = q.physicalType,
              typeLength = q.typeLength,
              logicalType = q.logicalType
            )
          case _ if decimalOf(q).exists((n, _) => decimalOf(p).exists(_._1 < n)) =>
            widerDecimal(p, q).getOrElse(p)
          case _ =>
            p
      case (g: ParquetField.Group, h: ParquetField.Group) if isVariant(g) || isVariant(h) =>
        g
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isList(g) && Assembly.isList(h) =>
        val e = asTable(listElement(g), listElement(h))
        g.copy(children =
          IndexedSeq(
            g.children(0) match
              case r: ParquetField.Group if isThreeLevel(g) =>
                r.copy(children = IndexedSeq(e))
              case _ =>
                // A struct left with one field would otherwise look like a 3-level list
                withName(e, TwoLevelElement)
          )
        )
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isMap(g) && Assembly.isMap(h) =>
        val kv = g.children(0).asInstanceOf[ParquetField.Group]
        val tv = h.children(0).asInstanceOf[ParquetField.Group]
        g.copy(children = IndexedSeq(kv.copy(children = kv.children.zip(tv.children).map(asTable))))
      case (g: ParquetField.Group, h: ParquetField.Group) if !isCollection(g) && !isCollection(h) =>
        g.copy(children =
          h.children.map(c => g.field(c.name).map(asTable(_, c)).getOrElse(missingField(c)))
        )
      case _ =>
        f

  /** Whether every struct field of a file's field is in the table's, so none is hidden on read */
  private def holdsOnlyTableFields(f: ParquetField, t: ParquetField): Boolean =
    (f, t) match
      case (g: ParquetField.Group, h: ParquetField.Group) if isVariant(g) || isVariant(h) =>
        true
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isList(g) && Assembly.isList(h) =>
        holdsOnlyTableFields(listElement(g), listElement(h))
      case (g: ParquetField.Group, h: ParquetField.Group)
          if Assembly.isMap(g) && Assembly.isMap(h) =>
        def keyValue(m: ParquetField.Group) =
          m.children(0).asInstanceOf[ParquetField.Group].children
        keyValue(g).zip(keyValue(h)).forall(holdsOnlyTableFields)
      case (g: ParquetField.Group, h: ParquetField.Group) if !isCollection(g) && !isCollection(h) =>
        g.children.forall(c => h.field(c.name).exists(holdsOnlyTableFields(c, _)))
      case _ =>
        true

  /** A repeated group's name that marks a 2-level list, whatever the group holds */
  private val TwoLevelElement = "array"

  private def isCollection(g: ParquetField.Group): Boolean = Assembly.isList(g) || Assembly.isMap(g)

  private def isVariant(f: ParquetField): Boolean = f.logicalType.contains(LogicalType.Variant)

  private def isThreeLevel(g: ParquetField.Group): Boolean = Assembly.isThreeLevelList(
    g,
    g.children(0)
  )

  /** The element of a LIST group: the child of the repeated group, or the repeated group itself */
  private def listElement(g: ParquetField.Group): ParquetField =
    if isThreeLevel(g) then
      g.children(0).asInstanceOf[ParquetField.Group].children(0)
    else
      g.children(0)

  private def asElement(e: ParquetField, threeLevel: Boolean): ParquetField =
    if threeLevel then
      e
    else
      withRepetition(e, Repetition.REQUIRED)

  /** A struct field that some files lack: null there, or an empty list when it is REPEATED */
  private def missingField(f: ParquetField): ParquetField =
    if f.isRepeated then
      f
    else
      withRepetition(f, Repetition.OPTIONAL)

  private def withName(f: ParquetField, name: String): ParquetField =
    f match
      case p: ParquetField.Primitive =>
        p.copy(name = name)
      case g: ParquetField.Group =>
        g.copy(name = name)

  /**
    * A file's vector in the dataset's type `f`, mirroring how the reader assembles a field: a
    * repeated field is a list of its values. Leaves widen, struct children follow the dataset's
    * fields by name, with nulls for fields the file lacks. A vector whose field already has the
    * dataset's shape passes through.
    */
  private def conformField(v: ColumnVector, f: ParquetField): ColumnVector =
    if sameShape(v.field, f) then
      v
    else
      v match
        case l: ListColumn if f.isRepeated =>
          ListColumn(f, l.offsets, conformValue(l.elements, f), l.nulls)
        case _ =>
          conformValue(v, f)

  /** [[conformField]] for a value, ignoring the field's own repetition */
  private def conformValue(v: ColumnVector, f: ParquetField): ColumnVector =
    (v, f) match
      case (s: StructColumn, g: ParquetField.Group) if isVariant(g) =>
        // Keep the file's (shredded) layout, which decoding reads, under the dataset's field
        val field =
          s.field match
            case fg: ParquetField.Group =>
              fg.copy(
                name = g.name,
                repetition = g.repetition,
                logicalType = g.logicalType,
                fieldId = g.fieldId
              )
            case other =>
              other
        StructColumn(field, s.size, s.children, s.nulls)
      case (l: ListColumn, g: ParquetField.Group) if Assembly.isList(g) =>
        val elements =
          if isThreeLevel(g) then
            conformField(l.elements, listElement(g))
          else
            conformValue(l.elements, listElement(g))
        ListColumn(g, l.offsets, elements, l.nulls)
      case (m: MapColumn, g: ParquetField.Group) if Assembly.isMap(g) =>
        val kv = g.children(0).asInstanceOf[ParquetField.Group]
        MapColumn(
          g,
          m.offsets,
          conformField(m.keys, kv.children(0)),
          conformField(m.values, kv.children(1)),
          m.nulls
        )
      case (s: StructColumn, g: ParquetField.Group) =>
        StructColumn(
          g,
          s.size,
          g.children
            .map { c =>
              s.child(c.name) match
                case Some(cv) =>
                  conformField(cv, c)
                case None =>
                  nullVector(c, s.size)
            },
          s.nulls
        )
      case _ =>
        widenVector(v, f)

  /** A primitive vector in the dataset's (possibly wider) type */
  private def widenVector(v: ColumnVector, f: ParquetField): ColumnVector =
    (v.field, f) match
      case (p: ParquetField.Primitive, q: ParquetField.Primitive)
          if p.physicalType != q.physicalType || p.logicalType != q.logicalType ||
            p.typeLength != q.typeLength =>
        v match
          case c: IntColumn if q.physicalType == PhysicalType.INT32 =>
            // INT(8) or INT(16) under a wider INT32: same values, the dataset's field
            IntColumn(q, c.values, c.nulls)
          case c: IntColumn if q.physicalType == PhysicalType.INT64 =>
            LongColumn(q, c.values.map(_.toLong), c.nulls)
          case c: IntColumn if q.physicalType == PhysicalType.DOUBLE =>
            DoubleColumn(q, c.values.map(_.toDouble), c.nulls)
          case c: FloatColumn if q.physicalType == PhysicalType.DOUBLE =>
            DoubleColumn(q, c.values.map(_.toDouble), c.nulls)
          case c: LongColumn if isInteger(q.physicalType) =>
            // Also an INT32 decimal that was read as Long
            LongColumn(q, c.values, c.nulls)
          case _ if decimalOf(q).isDefined && q.physicalType == PhysicalType.FIXED_LEN_BYTE_ARRAY =>
            fixedDecimals(v, q)
          case _ =>
            v
      case _ =>
        v

  /** Unscaled decimal values as big-endian two's complement numbers of the type's fixed length */
  private def fixedDecimals(v: ColumnVector, q: ParquetField.Primitive): ColumnVector =
    val width   = q.typeLength
    val n       = v.size
    val offsets = new Array[Int](n + 1)
    var i       = 0
    while i < n do
      offsets(i + 1) =
        if v.isNull(i) then
          offsets(i)
        else
          Math.addExact(offsets(i), width)
      i += 1
    val data                = new Array[Byte](offsets(n))
    def tooLarge(): Nothing =
      throw ParquetException.corrupt(s"a value of ${q.name} doesn't fit its decimal precision")
    def putLong(value: Long, at: Int): Unit =
      var rest = value
      var j    = at + width - 1
      while j >= at do
        data(j) = rest.toByte
        rest = rest >> 8
        j -= 1
      // What is left past the width is the sign of a value that fits
      if rest != (data(at) >> 7).toLong then
        tooLarge()
    def putBytes(b: Array[Byte], at: Int): Unit =
      val sign: Byte =
        if b.length > 0 && b(0) < 0 then
          -1
        else
          0
      val extra = b.length - width
      if extra > 0 then
        // Longer than the precision needs: only repeated sign bytes may go
        if (0 until extra).exists(b(_) != sign) || (b(extra) < 0) != (sign < 0) then
          tooLarge()
        System.arraycopy(b, extra, data, at, width)
      else
        java.util.Arrays.fill(data, at, at - extra, sign)
        System.arraycopy(b, 0, data, at - extra, b.length)
    i = 0
    while i < n do
      if !v.isNull(i) then
        v match
          case c: IntColumn =>
            putLong(c.values(i), offsets(i))
          case c: LongColumn =>
            putLong(c.values(i), offsets(i))
          case c: BinaryColumn =>
            putBytes(c.getBytes(i), offsets(i))
          case _ =>
            throw IllegalStateException(s"Unexpected vector of decimal column ${q.name}")
      i += 1
    BinaryColumn(q, offsets, data, v.nulls)

  end fixedDecimals

  // ---- Schemas ----

  /** Same type and nested structure, ignoring the field's own optionality and positions */
  private def sameShape(a: ParquetField, b: ParquetField): Boolean =
    (a, b) match
      case (p: ParquetField.Primitive, q: ParquetField.Primitive) =>
        p.physicalType == q.physicalType && p.typeLength == q.typeLength &&
        p.logicalType == q.logicalType
      case (g: ParquetField.Group, h: ParquetField.Group) if isVariant(g) && isVariant(h) =>
        true
      case (g: ParquetField.Group, h: ParquetField.Group) =>
        g.logicalType == h.logicalType && g.children.size == h.children.size &&
        g.children
          .zip(h.children)
          .forall((x, y) => x.name == y.name && x.repetition == y.repetition && sameShape(x, y))
      case _ =>
        false

  /**
    * How a file's columns differ from the first file's, by name, type, or nullability. Layouts that
    * read as the same type are equal: list and map wrapper names, how a file shreds a VARIANT, and
    * an INT32 with or without its integer annotation.
    */
  private[parquet] def schemaDifference(
      first: IndexedSeq[ParquetField],
      file: IndexedSeq[ParquetField]
  ): Option[String] =
    def full(f: ParquetField): String = s"${f.repetition.toString.toLowerCase} ${describe(f)}"

    def fields(
        a: IndexedSeq[ParquetField],
        b: IndexedSeq[ParquetField],
        parent: String
    ): Option[String] =
      val byName = b.map(f => f.name -> f).toMap
      a.iterator
        .map(f =>
          byName.get(f.name) match
            case Some(g) =>
              compare(f, g, s"${parent}${f.name}")
            case None =>
              Some(s"it has no column ${parent}${f.name}")
        )
        .collectFirst { case Some(d) =>
          d
        }
        .orElse {
          val names = a.map(_.name).toSet
          b.find(f => !names.contains(f.name))
            .map(f => s"it has another column, ${parent}${f.name}")
        }

    def compare(a: ParquetField, b: ParquetField, path: String): Option[String] =
      (a, b) match
        case _ if a.repetition != b.repetition =>
          Some(s"column ${path} is ${full(b)}, not ${full(a)}")
        case (g: ParquetField.Group, h: ParquetField.Group) if isVariant(g) && isVariant(h) =>
          None
        case (g: ParquetField.Group, h: ParquetField.Group)
            if Assembly.isList(g) && Assembly.isList(h) =>
          compare(
            asElement(listElement(g), isThreeLevel(g)),
            asElement(listElement(h), isThreeLevel(h)),
            s"${path}.element"
          )
        case (g: ParquetField.Group, h: ParquetField.Group)
            if Assembly.isMap(g) && Assembly.isMap(h) =>
          def entry(m: ParquetField.Group) = m.children(0).asInstanceOf[ParquetField.Group].children
          entry(g)
            .zip(entry(h))
            .zip(Seq("key", "value"))
            .flatMap { case ((x, y), name) =>
              compare(x, y, s"${path}.${name}")
            }
            .headOption
        case (g: ParquetField.Group, h: ParquetField.Group)
            if g.logicalType == h.logicalType && !isCollection(g) && !isCollection(h) =>
          fields(g.children, h.children, s"${path}.")
        case _ if sameShape(a, b) || numKind(a).exists(numKind(b).contains) =>
          None
        case _ =>
          Some(s"column ${path} is ${full(b)}, not ${full(a)}")

    fields(first, file, "")

  end schemaDifference

  private def describe(f: ParquetField): String =
    f match
      case p: ParquetField.Primitive =>
        val length =
          if p.physicalType == PhysicalType.FIXED_LEN_BYTE_ARRAY then
            s"(${p.typeLength})"
          else
            ""
        s"${p.physicalType}${length}${p.logicalType.map(t => s" ${t}").getOrElse("")}"
      case g: ParquetField.Group =>
        s"group${g.logicalType.map(t => s" ${t}").getOrElse("")} of ${g
            .children
            .map(_.name)
            .mkString(", ")}"

  private def withRepetition(f: ParquetField, r: Repetition): ParquetField =
    f match
      case p: ParquetField.Primitive =>
        p.copy(repetition = r)
      case g: ParquetField.Group =>
        g.copy(repetition = r)

  // ---- Vectors ----

  /** The positions `start` until `start + n` that aren't in `deleted` (sorted) */
  private def livePositions(deleted: Array[Long], start: Long, n: Int): Array[Long] =
    val out = scala.collection.mutable.ArrayBuilder.ofLong()
    var lo  = java.util.Arrays.binarySearch(deleted, start)
    if lo < 0 then
      lo = -lo - 1
    var d = lo
    var r = 0
    while r < n do
      val pos = start + r
      while d < deleted.length && deleted(d) < pos do
        d += 1
      if d >= deleted.length || deleted(d) != pos then
        out += pos
      r += 1
    out.result()

  /** The batch without the rows whose positions, `start` for its first row, are in `deleted` */
  private[parquet] def dropRows(b: ColumnBatch, deleted: Array[Long], start: Long): ColumnBatch =
    val rows = liveRows(deleted, start, b.numRows)
    if rows == null then
      b
    else
      ColumnBatch(rows.length, b.columns.map(ColumnVector.take(_, rows)))

  /**
    * The numbers of the rows, of `n` from position `start`, that aren't in `deleted` (sorted): null
    * when none is deleted
    */
  private[parquet] def liveRows(deleted: Array[Long], start: Long, n: Int): Array[Int] =
    var lo = java.util.Arrays.binarySearch(deleted, start)
    if lo < 0 then
      lo = -lo - 1
    if lo >= deleted.length || deleted(lo) >= start + n then
      null
    else
      val keep = scala.collection.mutable.ArrayBuilder.ofInt()
      var d    = lo
      var r    = 0
      while r < n do
        val pos = start + r
        while d < deleted.length && deleted(d) < pos do
          d += 1
        if d >= deleted.length || deleted(d) != pos then
          keep += r
        r += 1
      keep.result()

  /** A vector of n copies of a partition value */
  private[parquet] def constantVector(f: ParquetField.Primitive, v: Any, n: Int): ColumnVector =
    if v == null then
      nullVector(f, n)
    else
      v match
        case s: String =>
          constantVector(f, s.getBytes(StandardCharsets.UTF_8), n)
        case bytes: Array[Byte] =>
          val data    = new Array[Byte](bytes.length * n)
          val offsets = new Array[Int](n + 1)
          var i       = 0
          while i < n do
            System.arraycopy(bytes, 0, data, i * bytes.length, bytes.length)
            offsets(i + 1) = (i + 1) * bytes.length
            i += 1
          BinaryColumn(f, offsets, data, null)
        case i: Int =>
          IntColumn(f, Array.fill(n)(i), null)
        case l: Long =>
          LongColumn(f, Array.fill(n)(l), null)
        case d: LocalDate =>
          IntColumn(f, Array.fill(n)(d.toEpochDay.toInt), null)
        case t: LocalTime =>
          val units =
            f.logicalType match
              case Some(LogicalType.Time(_, unit)) =>
                t.toNanoOfDay / LogicalValues.nanosPerUnit(unit)
              case other =>
                throw IllegalStateException(s"Partition column ${f.name} is not a TIME: ${other}")
          if f.physicalType == PhysicalType.INT32 then
            IntColumn(f, Array.fill(n)(units.toInt), null)
          else
            LongColumn(f, Array.fill(n)(units), null)
        case other =>
          throw IllegalStateException(s"Unexpected partition value ${other}")

  /** A vector of n nulls shaped like `f`, for a column a file lacks */
  private[parquet] def nullVector(f: ParquetField, n: Int): ColumnVector =
    if f.isRepeated then
      // A repeated field holds an empty list in every row
      ListColumn(f, new Array[Int](n + 1), valueVector(f, 0, null), null)
    else
      valueVector(f, n, nullFlags(n))

  private def nullFlags(n: Int): Array[Boolean] =
    if n == 0 then
      null
    else
      Array.fill(n)(true)

  /** Mirrors how the reader assembles a field, ignoring the field's own repetition */
  private def valueVector(f: ParquetField, n: Int, nulls: Array[Boolean]): ColumnVector =
    f match
      case p: ParquetField.Primitive =>
        p.physicalType match
          case PhysicalType.BOOLEAN =>
            BooleanColumn(p, new Array[Boolean](n), nulls)
          case PhysicalType.INT32 =>
            IntColumn(p, new Array[Int](n), nulls)
          case PhysicalType.INT64 =>
            LongColumn(p, new Array[Long](n), nulls)
          case PhysicalType.FLOAT =>
            FloatColumn(p, new Array[Float](n), nulls)
          case PhysicalType.DOUBLE =>
            DoubleColumn(p, new Array[Double](n), nulls)
          case _ =>
            BinaryColumn(p, new Array[Int](n + 1), Array.emptyByteArray, nulls)
      case g: ParquetField.Group if Assembly.isList(g) =>
        val r        = g.children(0)
        val elements =
          if Assembly.isThreeLevelList(g, r) then
            nullVector(r.asInstanceOf[ParquetField.Group].children(0), 0)
          else
            valueVector(r, 0, null)
        ListColumn(g, new Array[Int](n + 1), elements, nulls)
      case g: ParquetField.Group if Assembly.isMap(g) =>
        val kv = g.children(0).asInstanceOf[ParquetField.Group]
        MapColumn(
          g,
          new Array[Int](n + 1),
          nullVector(kv.children(0), 0),
          nullVector(kv.children(1), 0),
          nulls
        )
      case g: ParquetField.Group =>
        StructColumn(g, n, g.children.map(nullVector(_, n)), nulls)

end ParquetDataset
