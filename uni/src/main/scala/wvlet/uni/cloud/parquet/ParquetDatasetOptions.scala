package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.iceberg.IcebergTable.SnapshotChoice
import wvlet.uni.cloud.parquet.format.FileMetaData

import java.time.Instant

/**
  * How [[Parquet.dataset]] finds files and reads partition folders. Per-read settings (columns,
  * filters, batch size) stay in [[ParquetReadOptions]].
  *
  * @param partitionTypes
  *   the type of each `key=value` partition folder key. Keys not listed are STRING, so a type never
  *   changes with the data. Supported: [[ParquetType.STRING]], [[ParquetType.INT32]],
  *   [[ParquetType.INT64]], [[ParquetType.DATE]] (ISO dates such as `2026-11-20`), and
  *   [[ParquetType.TIME_MILLIS]], [[ParquetType.TIME_MICROS]], and [[ParquetType.TIME_NANOS]] (ISO
  *   times such as `09:30:00`).
  * @param fileExtension
  *   keep only files ending with this extension, such as `.parquet`. By default every file is kept
  *   except those under a folder or with a name starting with `_` or `.`, so files that Hive or
  *   Trino write without an extension are read too.
  * @param prefetch
  *   how many file footers a read fetches at a time (sync reads on the JVM, and async reads
  *   everywhere)
  * @param readCommonMetadata
  *   read `_common_metadata` at the root, which [[Parquet.writeDataset]] writes, for the partition
  *   types and for the schema of a dataset without files. Types set with [[withPartitionType]] win.
  * @param hivePartitioning
  *   read `key=value` folders as partition columns. False reads the files alone, whatever their
  *   folders are called, as DuckDB's `hive_partitioning = false` does. Only for plain Parquet
  *   files: a Delta or Iceberg table records its own partitions.
  * @param strictSchema
  *   fail a read when the files it opens don't have the same columns: the same names, types, and
  *   nullability, in any order. By default, a column that a file lacks reads as null, and numeric
  *   types widen. Different layouts of one type, such as list wrapper names, are not differences.
  *   Files that a partition filter skips are not checked. Only for plain Parquet files: the schema
  *   of a Delta or Iceberg table tells how its files evolved.
  * @param tableFormat
  *   how a root is read: [[ParquetTableFormat.Auto]] reads a root with a `_delta_log/` folder as a
  *   Delta Lake table, a root with a `metadata/` folder with `.metadata.json` files as an Apache
  *   Iceberg table, and any other root as Parquet files
  * @param version
  *   the Delta table version to read, instead of the latest
  * @param snapshotId
  *   the Iceberg snapshot to read, instead of the table's current snapshot. Set at most one of
  *   `snapshotId`, `snapshotAsOf`, and `snapshotRef`
  * @param footerReader
  *   returns a data file's footer, in place of the dataset opening the file to parse it: for a
  *   caller that keeps parsed footers across datasets, such as a cache keyed by each file's size
  *   and last-modified time. It must return the footer of the file as listed (not of a newer
  *   version), is called from several threads at once, and blocks the read that calls it, also in
  *   the `...Async` reads
  * @param snapshotAsOf
  *   read the Iceberg snapshot that was current at this time
  * @param snapshotRef
  *   read the Iceberg snapshot that this branch or tag names
  */
case class ParquetDatasetOptions(
    partitionTypes: Map[String, ParquetType.Primitive] = Map.empty,
    fileExtension: Option[String] = None,
    prefetch: Int = 4,
    readCommonMetadata: Boolean = true,
    hivePartitioning: Boolean = true,
    strictSchema: Boolean = false,
    tableFormat: ParquetTableFormat = ParquetTableFormat.Auto,
    version: Option[Long] = None,
    snapshotId: Option[Long] = None,
    footerReader: Option[DatasetFile => FileMetaData] = None,
    snapshotAsOf: Option[Instant] = None,
    snapshotRef: Option[String] = None
):
  def withPartitionType(key: String, tpe: ParquetType.Primitive): ParquetDatasetOptions =
    require(
      ParquetDatasetOptions.PartitionTypes.contains(tpe),
      s"Unsupported partition type for ${key}: ${tpe}. Use STRING, INT32, INT64, DATE, or a TIME type"
    )
    copy(partitionTypes = partitionTypes + (key -> tpe))

  def noPartitionType(key: String): ParquetDatasetOptions = copy(partitionTypes =
    partitionTypes - key
  )

  def withFileExtension(ext: String): ParquetDatasetOptions = copy(fileExtension = Some(ext))
  def noFileExtension(): ParquetDatasetOptions              = copy(fileExtension = None)

  def withReadCommonMetadata(enabled: Boolean): ParquetDatasetOptions = copy(readCommonMetadata =
    enabled
  )

  /** Whether `key=value` folders become partition columns; see `hivePartitioning` */
  def withHivePartitioning(enabled: Boolean): ParquetDatasetOptions = copy(hivePartitioning =
    enabled
  )

  /** Whether files with different columns are an error; see `strictSchema` */
  def withStrictSchema(enabled: Boolean): ParquetDatasetOptions = copy(strictSchema = enabled)

  def withTableFormat(format: ParquetTableFormat): ParquetDatasetOptions = copy(tableFormat =
    format
  )

  /** Reads this version of a Delta table (time travel) instead of the latest */
  def withVersion(version: Long): ParquetDatasetOptions =
    require(version >= 0, s"version must not be negative: ${version}")
    copy(version = Some(version))

  def noVersion(): ParquetDatasetOptions = copy(version = None)

  /** Reads this snapshot of an Iceberg table (time travel) instead of the current one */
  def withSnapshotId(id: Long): ParquetDatasetOptions = copy(snapshotId = Some(id))

  def noSnapshotId(): ParquetDatasetOptions = copy(snapshotId = None)

  /**
    * Reads the snapshot that was current in an Iceberg table at this time, by the table's snapshot
    * log, with the schema the snapshot was written with
    */
  def withSnapshotAsOf(time: Instant): ParquetDatasetOptions = copy(snapshotAsOf = Some(time))

  def noSnapshotAsOf(): ParquetDatasetOptions = copy(snapshotAsOf = None)

  /**
    * Reads the snapshot that a branch or tag of an Iceberg table names. A branch reads with the
    * table's current schema, and a tag with its snapshot's.
    */
  def withSnapshotRef(name: String): ParquetDatasetOptions = copy(snapshotRef = Some(name))

  def noSnapshotRef(): ParquetDatasetOptions = copy(snapshotRef = None)

  private[parquet] def choosesSnapshot: Boolean =
    snapshotId.isDefined || snapshotAsOf.isDefined || snapshotRef.isDefined

  private[parquet] def snapshotChoice: SnapshotChoice =
    snapshotId.map(SnapshotChoice.Id(_)).toSeq ++ snapshotAsOf.map(SnapshotChoice.AsOf(_)) ++
      snapshotRef.map(SnapshotChoice.Ref(_)) match
      case Seq() =>
        SnapshotChoice.Current
      case Seq(one) =>
        one
      case several =>
        throw IllegalArgumentException(
          s"Set only one of withSnapshotId, withSnapshotAsOf, and withSnapshotRef: ${several
              .mkString(", ")}"
        )

  /** Reads each data file's footer with `read` instead of parsing the file; see `footerReader` */
  def withFooterReader(read: DatasetFile => FileMetaData): ParquetDatasetOptions = copy(
    footerReader = Some(read)
  )

  def noFooterReader(): ParquetDatasetOptions = copy(footerReader = None)

  def withPrefetch(files: Int): ParquetDatasetOptions =
    require(files > 0, s"prefetch must be positive: ${files}")
    copy(prefetch = files)

end ParquetDatasetOptions

/** How [[Parquet.dataset]] reads a root */
enum ParquetTableFormat:
  /**
    * A Delta Lake table when the root has a `_delta_log/` folder, an Iceberg table when it has a
    * `metadata/` folder with `.metadata.json` files (or is such a file), Parquet files otherwise
    */
  case Auto

  /** Every Parquet file under the root, even when it is a table */
  case Files

  /** A Delta Lake table: only the files of the chosen version, as its `_delta_log/` records */
  case Delta

  /**
    * An Apache Iceberg table: only the data files of the chosen snapshot, as its `metadata/`
    * records
    */
  case Iceberg

object ParquetDatasetOptions:
  val default: ParquetDatasetOptions = ParquetDatasetOptions()

  private[parquet] val PartitionTypes: Set[ParquetType.Primitive] = Set(
    ParquetType.STRING,
    ParquetType.INT32,
    ParquetType.INT64,
    ParquetType.DATE,
    ParquetType.TIME_MILLIS,
    ParquetType.TIME_MICROS,
    ParquetType.TIME_NANOS
  )
