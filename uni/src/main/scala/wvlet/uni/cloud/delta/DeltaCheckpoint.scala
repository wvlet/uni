package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.cloud.parquet.ParquetColumn
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*

import java.nio.charset.StandardCharsets

/**
  * Builds classic single-file Delta checkpoints (`{version}.checkpoint.parquet`): one row per
  * action, in the column layout Spark writes, so every Delta reader can start from it.
  */
private[cloud] object DeltaCheckpoint:
  val LastCheckpoint = "_last_checkpoint"

  private val CheckpointInterval = "delta.checkpointInterval"
  private val DefaultInterval    = 10L
  private val Retention          = "delta.deletedFileRetentionDuration"
  private val DefaultRetention   = 7L * 24 * 3600 * 1000

  def fileName(version: Long): String =
    val s = version.toString
    s"${"0" * (20 - s.length)}${s}.checkpoint.parquet"

  /** Commits between checkpoints: the table's `delta.checkpointInterval`, or 10 */
  def interval(metaData: JSONObject): Long = config(metaData, CheckpointInterval)
    .flatMap(_.trim.toLongOption)
    .filter(_ >= 1)
    .getOrElse(DefaultInterval)

  def isDue(version: Long, metaData: JSONObject): Boolean =
    version > 0 && version % interval(metaData) == 0

  private def config(metaData: JSONObject, key: String): Option[String] =
    metaData.get("configuration") match
      case Some(o: JSONObject) =>
        o.get(key)
          .collect { case JSONString(v) =>
            v
          }
      case _ =>
        None

  /**
    * How long a tombstone is kept, in milliseconds: `delta.deletedFileRetentionDuration`, or a
    * week. None when the value doesn't parse, which keeps every tombstone.
    */
  def retentionMillis(metaData: JSONObject): Option[Long] =
    config(metaData, Retention) match
      case None =>
        Some(DefaultRetention)
      case Some(v) =>
        parseInterval(v)

  private val UnitMillis: Map[String, Long] = Map(
    "week"        -> 7L * 24 * 3600 * 1000,
    "day"         -> 24L * 3600 * 1000,
    "hour"        -> 3600L * 1000,
    "minute"      -> 60L * 1000,
    "second"      -> 1000L,
    "millisecond" -> 1L
  )

  /** An interval such as `interval 1 week` or `interval 2 days 12 hours` */
  def parseInterval(s: String): Option[Long] =
    val words =
      s.trim.toLowerCase.split("\\s+").toList match
        case "interval" :: rest =>
          rest
        case all =>
          all
    if words.isEmpty || words.size % 2 != 0 then
      None
    else
      val parts =
        words
          .grouped(2)
          .map {
            case n :: u :: Nil =>
              for
                count <- n.toLongOption.filter(_ >= 0)
                unit  <- UnitMillis.get(u.stripSuffix("s"))
              yield count * unit
            case _ =>
              None
          }
          .toSeq
      if parts.forall(_.isDefined) then
        Some(parts.flatten.sum)
      else
        None

  /** A checkpoint's bytes, and the number of actions and live files in it */
  case class Built(bytes: Array[Byte], actions: Long, addFiles: Long)

  /** The checkpoint of a table state, at `now` in epoch milliseconds for tombstone expiry */
  def build(
      protocol: JSONObject,
      metaData: JSONObject,
      state: DeltaLog.LogState,
      now: Long
  ): Built =
    val retention                    = retentionMillis(metaData)
    def kept(r: JSONObject): Boolean =
      retention match
        case None =>
          true
        case Some(ms) =>
          r.get("deletionTimestamp") match
            // A tombstone without a time is kept: keeping one too long is always safe
            case Some(JSONLong(t)) =>
              t >= now - ms
            case Some(JSONDouble(t)) =>
              t.toLong >= now - ms
            case _ =>
              true

    val rows = Seq.newBuilder[JSONObject]
    rows += JSONObject(Seq("protocol" -> protocol))
    rows += JSONObject(Seq("metaData" -> metaData))
    state.txns.values.foreach(t => rows += JSONObject(Seq("txn" -> t)))
    state.adds.values.foreach(a => rows += JSONObject(Seq("add" -> snapshotAction(a))))
    state
      .removes
      .values
      .filter(kept)
      .foreach(r => rows += JSONObject(Seq("remove" -> snapshotAction(r))))
    val all = rows.result()

    val out = java.io.ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, Schema)
    try all.foreach(r => w.write(r.toJSON))
    finally w.close()
    Built(out.toByteArray, all.size, state.adds.size)

  end build

  /** A file action as a checkpoint holds it: no data change, and partition values always set */
  private def snapshotAction(a: JSONObject): JSONObject =
    val fields = a.v.filterNot((k, _) => k == "dataChange") :+ ("dataChange" -> JSONBoolean(false))
    val withPartitions =
      if fields.exists((k, v) => k == "partitionValues" && v.isInstanceOf[JSONObject]) then
        fields
      else
        fields.filterNot(_._1 == "partitionValues") :+ ("partitionValues" -> JSONObject(Seq.empty))
    JSONObject(withPartitions)

  /** The `_last_checkpoint` hint for a checkpoint at `version` */
  def lastCheckpoint(version: Long, built: Built): Array[Byte] = JSONObject(
    Seq(
      "version"       -> JSONLong(version),
      "size"          -> JSONLong(built.actions),
      "sizeInBytes"   -> JSONLong(built.bytes.length),
      "numOfAddFiles" -> JSONLong(built.addFiles)
    )
  ).toJSON.getBytes(StandardCharsets.UTF_8)

  /** The version a `_last_checkpoint` names, or none when it doesn't parse */
  def lastCheckpointVersion(bytes: Array[Byte]): Option[Long] =
    try
      JSON.parse(String(bytes, StandardCharsets.UTF_8)) match
        case o: JSONObject =>
          o.get("version") match
            case Some(JSONLong(v)) =>
              Some(v)
            case Some(JSONDouble(v)) =>
              Some(v.toLong)
            case _ =>
              None
        case _ =>
          None
    catch
      case _: Exception =>
        None

  // ---- The checkpoint schema, as Spark writes it ----

  private def opt(name: String, tpe: ParquetType): ParquetColumn = ParquetColumn(
    name,
    tpe,
    Repetition.OPTIONAL
  )

  private def struct(name: String, columns: ParquetColumn*): ParquetColumn = opt(
    name,
    ParquetType.Struct(columns)
  )

  private def stringMap(name: String): ParquetColumn = opt(
    name,
    ParquetType.MapOf(ParquetType.STRING, ParquetType.STRING, optionalValues = true)
  )

  private def stringList(name: String): ParquetColumn = opt(
    name,
    ParquetType.ListOf(ParquetType.STRING, optionalElements = true)
  )

  private val DeletionVector = struct(
    "deletionVector",
    opt("storageType", ParquetType.STRING),
    opt("pathOrInlineDv", ParquetType.STRING),
    opt("offset", ParquetType.INT32),
    opt("sizeInBytes", ParquetType.INT32),
    opt("cardinality", ParquetType.INT64),
    opt("maxRowIndex", ParquetType.INT64)
  )

  val Schema: ParquetSchema = ParquetSchema.fromColumns(
    "spark_schema",
    Seq(
      struct(
        "txn",
        opt("appId", ParquetType.STRING),
        opt("version", ParquetType.INT64),
        opt("lastUpdated", ParquetType.INT64)
      ),
      struct(
        "add",
        opt("path", ParquetType.STRING),
        stringMap("partitionValues"),
        opt("size", ParquetType.INT64),
        opt("modificationTime", ParquetType.INT64),
        opt("dataChange", ParquetType.BOOLEAN),
        opt("stats", ParquetType.STRING),
        stringMap("tags"),
        DeletionVector,
        opt("baseRowId", ParquetType.INT64),
        opt("defaultRowCommitVersion", ParquetType.INT64),
        opt("clusteringProvider", ParquetType.STRING)
      ),
      struct(
        "remove",
        opt("path", ParquetType.STRING),
        opt("deletionTimestamp", ParquetType.INT64),
        opt("dataChange", ParquetType.BOOLEAN),
        opt("extendedFileMetadata", ParquetType.BOOLEAN),
        stringMap("partitionValues"),
        opt("size", ParquetType.INT64),
        stringMap("tags"),
        DeletionVector,
        opt("baseRowId", ParquetType.INT64),
        opt("defaultRowCommitVersion", ParquetType.INT64)
      ),
      struct(
        "metaData",
        opt("id", ParquetType.STRING),
        opt("name", ParquetType.STRING),
        opt("description", ParquetType.STRING),
        struct("format", opt("provider", ParquetType.STRING), stringMap("options")),
        opt("schemaString", ParquetType.STRING),
        stringList("partitionColumns"),
        stringMap("configuration"),
        opt("createdTime", ParquetType.INT64)
      ),
      struct(
        "protocol",
        opt("minReaderVersion", ParquetType.INT32),
        opt("minWriterVersion", ParquetType.INT32),
        stringList("readerFeatures"),
        stringList("writerFeatures")
      )
    )
  )

end DeltaCheckpoint
