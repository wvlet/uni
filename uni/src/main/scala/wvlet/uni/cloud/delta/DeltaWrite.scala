package wvlet.uni.cloud.delta

import wvlet.uni.cloud.iceberg.IcebergWrite
import wvlet.uni.cloud.parquet.ParquetDataset.Listed
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetWriteMode
import wvlet.uni.json.JSON.*
import wvlet.uni.util.UUIDv4

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate

/**
  * Commits to a Delta Lake table: data files go under the table root in Hive-style partition
  * folders, and each write adds one `_delta_log/{version}.json`, created only if that version
  * doesn't exist yet.
  *
  * The I/O is a chain of [[IcebergWrite.Step]]s, so the sync and async writers run the same commit.
  */
private[cloud] object DeltaWrite:
  import IcebergWrite.Step

  /** `root` ends with the platform separator or `/` */
  case class Layout(root: String, objects: Boolean):
    private val sep =
      if objects then
        "/"
      else
        wvlet.uni.io.IOPath.separator

    val logDir: String = s"${root}${DeltaLog.LogDir}${sep}"

    def commitPath(version: Long): String = s"${logDir}${commitName(version)}"

    def checkpointPath(version: Long): String = s"${logDir}${DeltaCheckpoint.fileName(version)}"

    val lastCheckpointPath: String = s"${logDir}${DeltaCheckpoint.LastCheckpoint}"

    /** The path of a file of this write, relative to the root, as an `add` action records it */
    def actionPath(path: String): String = uriPath(path.substring(root.length).replace('\\', '/'))

  /** A commit that landed */
  case class Committed(version: Long)

  /** A data file of this write, with Delta's string form of each partition value (null for null) */
  case class DataFile(
      path: String,
      partitionValues: Seq[(String, String)],
      size: Long,
      stats: String
  )

  /** A top-level column's statistics in a data file */
  case class ColumnStats(name: String, nulls: Option[Long], min: Option[Any], max: Option[Any])

  /** Reader features a write may meet: they don't change how files are added or removed */
  private val ReaderFeatures: Set[String] = DeltaLog.SupportedReaderFeatures + "deletionVectors"

  private val WriterFeatures: Set[String] = Set(
    "appendOnly",
    "invariants",
    "timestampNtz",
    "vacuumProtocolCheck",
    "typeWidening",
    "typeWidening-preview",
    "deletionVectors"
  )

  /** The features a writer version from 3 to 6 requires */
  private val VersionFeatures: Map[Long, Seq[String]] = Map(
    3L -> Seq("checkConstraints"),
    4L -> Seq("checkConstraints", "generatedColumns", "changeDataFeed"),
    5L -> Seq("checkConstraints", "generatedColumns", "changeDataFeed", "columnMapping"),
    6L ->
      Seq(
        "checkConstraints",
        "generatedColumns",
        "changeDataFeed",
        "columnMapping",
        "identityColumns"
      )
  )

  /** Delta types a partition column may have: the ones the dataset writer partitions by */
  private val PartitionTypes: Set[String] = Set("string", "integer", "long", "date")

  private val AppendOnly = "delta.appendOnly"

  def commitName(version: Long): String =
    val s = version.toString
    s"${"0" * (20 - s.length)}${s}.json"

  // ---- Loading ----

  /** The table at its latest version, or none when the root has no Delta log yet */
  def load(layout: Layout): Step[Option[DeltaLog.Snapshot]] = load(
    layout,
    None,
    // The next commit's checkpoint reuses the loaded actions
    s => DeltaCheckpoint.isDue(s.version + 1, s.metaData)
  )

  /** The table at `version`, or at its latest version, with its whole actions if `keepState` */
  def load(
      layout: Layout,
      version: Option[Long],
      keepState: DeltaLog.Snapshot => Boolean
  ): Step[Option[DeltaLog.Snapshot]] = Step.ListDir(
    layout.logDir,
    names =>
      val listed = names.map(n => Listed(s"${layout.logDir}${n}", -1L, Seq(DeltaLog.LogDir, n)))
      if !names.exists(n => DeltaLog.CommitFile.matches(n) || n.contains(".checkpoint.")) then
        Step.Done(None)
      else
        val plan = DeltaLog.plan(layout.root, listed, version)
        fetchAll(plan.files.map(_.path).toIndexedSeq, Vector.empty) { bytes =>
          val s = DeltaLog.replay(layout.root, plan, bytes, forWrite = true)
          Step.Done(
            Some(
              if keepState(s) then
                s.copy(state = Some(DeltaLog.logState(plan, bytes)))
              else
                s
            )
          )
        }
  )

  private def fetchAll[A](paths: IndexedSeq[String], acc: Vector[Array[Byte]])(
      next: Seq[Array[Byte]] => Step[A]
  ): Step[A] =
    if acc.size == paths.size then
      next(acc)
    else
      Step.Fetch(paths(acc.size), b => fetchAll(paths, acc :+ b)(next))

  // ---- Planning ----

  /**
    * A write bound to the table: `partitionBy` names the rows' partition columns, and
    * `tablePartitions` the same columns as the table names them
    */
  case class Plan(
      layout: Layout,
      base: Option[DeltaLog.Snapshot],
      mode: ParquetWriteMode,
      partitionBy: IndexedSeq[String],
      tablePartitions: IndexedSeq[String],
      created: Option[(JSONObject, JSONObject)]
  )

  /** Checks the write against the table (or the table it creates) before any file is written */
  def plan(
      layout: Layout,
      base: Option[DeltaLog.Snapshot],
      schema: ParquetSchema,
      partitionBy: Seq[String],
      mode: ParquetWriteMode,
      properties: Map[String, String]
  ): Plan =
    val root = layout.root
    base match
      case None =>
        val refused = properties.keys.filter(k => k.startsWith("delta.") && k != AppendOnly)
        if refused.nonEmpty then
          throw ParquetException(
            s"Uni creates Delta tables with no table features but appendOnly, so it can't set ${refused
                .toSeq
                .sorted
                .mkString(", ")}"
          )
        val keys = partitionBy.toIndexedSeq
        Plan(layout, None, mode, keys, keys, Some(newTable(schema, keys, properties)))
      case Some(s) =>
        if mode == ParquetWriteMode.ErrorIfExists then
          throw ParquetException(
            s"${root} is already a Delta table (version ${s
                .version}). Pick a mode with withMode: Append, Overwrite, or OverwritePartitions"
          )
        if properties.nonEmpty then
          throw ParquetException(
            s"withTableProperties sets the properties of a new Delta table, but ${root} exists"
          )
        checkWritable(root, s, mode)
        checkSchema(root, s, schema)
        val fields = DeltaLog.fields(s.schema)
        if partitionBy.nonEmpty &&
          partitionBy.map(_.toLowerCase) != s.partitionColumns.map(_.toLowerCase)
        then
          throw ParquetException(
            s"${root} is partitioned by (${s
                .partitionColumns
                .mkString(", ")}), but the write asks for (${partitionBy.mkString(", ")})"
          )
        val rowNames = s
          .partitionColumns
          .map { c =>
            fields.find(_._1 == c).map(_._2) match
              case Some(JSONString(t)) if PartitionTypes.contains(t) =>
              case t                                                 =>
                throw ParquetException(
                  s"Partition column ${c} of ${root} has the Delta type ${t
                      .map(_.toJSON)
                      .getOrElse("(missing)")}; Uni writes partitions of type ${PartitionTypes
                      .toSeq
                      .sorted
                      .mkString(", ")}"
                )
            schema.fields.find(_.name.equalsIgnoreCase(c)).map(_.name).getOrElse(c)
          }
        Plan(layout, base, mode, rowNames, s.partitionColumns, None)
    end match

  end plan

  private def newTable(
      schema: ParquetSchema,
      partitionBy: Seq[String],
      properties: Map[String, String]
  ): (JSONObject, JSONObject) =
    val struct     = DeltaSchema.schemaJson(schema)
    val appendOnly = properties.get(AppendOnly).exists(_.equalsIgnoreCase("true"))
    val protocol   =
      if DeltaSchema.hasTimestampNtz(struct) then
        val writer = Seq("timestampNtz") ++ Seq("appendOnly").filter(_ => appendOnly)
        JSONObject(
          Seq(
            "minReaderVersion" -> JSONLong(3),
            "minWriterVersion" -> JSONLong(7),
            "readerFeatures"   -> JSONArray(IndexedSeq(JSONString("timestampNtz"))),
            "writerFeatures"   -> JSONArray(writer.map(JSONString(_)).toIndexedSeq)
          )
        )
      else
        JSONObject(Seq("minReaderVersion" -> JSONLong(1), "minWriterVersion" -> JSONLong(2)))
    val metaData = JSONObject(
      Seq(
        "id"     -> JSONString(UUIDv4.newUUID().toString),
        "format" ->
          JSONObject(Seq("provider" -> JSONString("parquet"), "options" -> JSONObject(Seq.empty))),
        "schemaString"     -> JSONString(struct.toJSON),
        "partitionColumns" -> JSONArray(partitionBy.map(JSONString(_)).toIndexedSeq),
        "configuration"    ->
          JSONObject(properties.toSeq.sortBy(_._1).map((k, v) => k -> JSONString(v))),
        "createdTime" -> JSONLong(System.currentTimeMillis())
      )
    )
    (protocol, metaData)

  end newTable

  private def features(p: JSONObject, key: String): Seq[String] =
    p.get(key) match
      case Some(JSONArray(vs)) =>
        vs.collect { case JSONString(s) =>
          s
        }
      case _ =>
        Seq.empty

  private def version(p: JSONObject, key: String): Long =
    p.get(key) match
      case Some(JSONLong(v)) =>
        v
      case Some(JSONDouble(v)) =>
        v.toLong
      case _ =>
        -1L

  /** Fails unless every requirement of the table's protocol is one this write meets */
  private def checkWritable(root: String, s: DeltaLog.Snapshot, mode: ParquetWriteMode): Unit =
    val p       = s.protocol
    val reader  = version(p, "minReaderVersion")
    val writer  = version(p, "minWriterVersion")
    val refused = Seq.newBuilder[String]
    reader match
      case 1 =>
      case 2 =>
        refused += "columnMapping"
      case 3 =>
        refused ++= features(p, "readerFeatures").filterNot(ReaderFeatures.contains)
      case v =>
        refused += s"reader version ${v}"
    writer match
      case 1 | 2 =>
      case 7     =>
        refused ++= features(p, "writerFeatures").filterNot(WriterFeatures.contains)
      case v =>
        refused ++= VersionFeatures.getOrElse(v, Seq(s"writer version ${v}"))
    val unsupported = refused.result().distinct
    if unsupported.nonEmpty then
      throw ParquetException(
        s"${root} uses Delta features that Uni doesn't write: ${unsupported.mkString(", ")}"
      )
    val overwrite = mode != ParquetWriteMode.Append
    val config    =
      s.metaData.get("configuration") match
        case Some(o: JSONObject) =>
          o
        case _ =>
          JSONObject(Seq.empty)
    val appendOnly = config
      .get(AppendOnly)
      .exists {
        case JSONString(v) =>
          v.equalsIgnoreCase("true")
        case _ =>
          false
      }
    if overwrite && appendOnly then
      throw ParquetException(s"${root} is append-only (${AppendOnly}), so it can't be overwritten")
    if s.schema.toJSON.contains("delta.invariants") then
      throw ParquetException(
        s"${root} has column invariants (delta.invariants), which Uni doesn't check"
      )

  end checkWritable

  /** Fails unless the rows have the table's columns, by name, with the same types */
  private def checkSchema(root: String, s: DeltaLog.Snapshot, schema: ParquetSchema): Unit =
    def mismatch(msg: String): Nothing =
      throw ParquetException(s"The rows don't match the schema of ${root}: ${msg}")
    val table = DeltaLog.fields(s.schema)
    table.foreach { (name, tpe, nullable) =>
      val f = schema
        .fields
        .find(_.name.equalsIgnoreCase(name))
        .getOrElse(mismatch(s"column ${name} is missing"))
      val written = DeltaSchema.typeOf(f).sparkType
      if DeltaSchema.shape(written) != DeltaSchema.shape(tpe) then
        mismatch(s"column ${name} is ${tpe.toJSON}, but the rows have ${written.toJSON}")
      if !nullable && f.isOptional then
        mismatch(s"column ${name} is NOT NULL, but the rows' ${f.name} is optional")
    }
    schema
      .fields
      .find(f => !table.exists(_._1.equalsIgnoreCase(f.name)))
      .foreach(f => mismatch(s"column ${f.name} is not in the table"))

  // ---- Committing ----

  /**
    * The commit of a write. Losing the race for a version reads the commits that landed in between:
    * an append retries after them, up to [[IcebergWrite.MaxAttempts]] tries; a change to the
    * protocol or schema, or to the files an overwrite replaces, fails the write.
    */
  final class CommitState(
      plan: Plan,
      files: IndexedSeq[DataFile],
      touched: Set[Map[String, String]]
  ) extends IcebergWrite.Commit[Committed]:
    private val txnId = UUIDv4.newUUID().toString
    private val root  = plan.layout.root
    // The version of a create whose outcome isn't known
    private var pending = Option.empty[Long]
    // The version this commit landed at, and the bytes of the last attempt
    private var landed     = Option.empty[Long]
    private var lastCommit = Array.emptyByteArray

    def writtenFiles: Seq[String] = Seq.empty

    def mayHaveCommitted: Boolean = pending.isDefined

    /** Whether there is anything to commit: a new table, files, or files to remove */
    def isEmpty: Boolean = plan.base.isDefined && files.isEmpty && removals.isEmpty

    private lazy val removals: IndexedSeq[DeltaLog.AddFile] =
      plan.base match
        case None =>
          IndexedSeq.empty
        case Some(s) =>
          plan.mode match
            case ParquetWriteMode.Overwrite =>
              s.files
            case ParquetWriteMode.OverwritePartitions =>
              s.files.filter(f => touched.contains(partitionsOf(f.partitionValues)))
            case _ =>
              IndexedSeq.empty

    private lazy val removedPaths: Set[String] = removals.map(_.path).toSet

    private def partitionsOf(values: Map[String, String]): Map[String, String] =
      plan.tablePartitions.map(k => k -> values.getOrElse(k, null)).toMap

    def run(): Step[Committed] =
      plan.base match
        case None =>
          attempt(0L, 1)
        case Some(s) =>
          attempt(s.version + 1, 1)

    private def attempt(v: Long, n: Int): Step[Committed] =
      pending = Some(v)
      lastCommit = commitBytes()
      Step.Create(
        plan.layout.commitPath(v),
        lastCommit,
        created =>
          if created then
            landed = Some(v)
            Step.Done(Committed(v))
          else
            pending = None
            if plan.base.isEmpty then
              fail(
                s"Another writer created the Delta table ${root} while this write ran. Write again with withMode(ParquetWriteMode.Append)"
              )
            else if n >= IcebergWrite.MaxAttempts then
              fail(s"Other writers kept committing to ${root}; gave up after ${n} attempts")
            else
              checkConflicts(v)(latest => attempt(latest + 1, n + 1))
      )

    private def fail(msg: String): Nothing = throw ParquetException(msg)

    /** Reads the commits from `from` on, and fails if one conflicts with this write */
    private def checkConflicts(from: Long)(next: Long => Step[Committed]): Step[Committed] = Step
      .ListDir(
        plan.layout.logDir,
        names =>
          val versions = names.collect { case DeltaLog.CommitFile(v) =>
            v.toLong
          }
          val latest = (versions :+ from).max
          val paths  = (from to latest).map(plan.layout.commitPath)
          fetchAll(paths, Vector.empty) { all =>
            all
              .zip(from to latest)
              .foreach((bytes, v) =>
                DeltaLog.actions(bytes, paths((v - from).toInt)).foreach(check(v, _))
              )
            next(latest)
          }
      )

    private def check(v: Long, action: JSONObject): Unit = action
      .v
      .foreach {
        case ("protocol" | "metaData", _) =>
          fail(
            s"Another writer changed the protocol or schema of ${root} in version ${v} while this write ran"
          )
        case ("add" | "remove", a: JSONObject) if plan.mode == ParquetWriteMode.Overwrite =>
          fail(
            s"Another writer changed the files of ${root} in version ${v}, which this overwrite would drop"
          )
        // A remove may leave out partitionValues, so a file this write removes counts by its path
        case ("add" | "remove", a: JSONObject)
            if plan.mode == ParquetWriteMode.OverwritePartitions && (
              touched.contains(partitionsOf(DeltaLog.partitionValues(a))) ||
                a.get("path")
                  .exists {
                    case JSONString(path) =>
                      removedPaths.contains(path)
                    case _ =>
                      false
                  }
            ) =>
          fail(
            s"Another writer changed the files of ${root} in version ${v}, in a partition this write replaces"
          )
        case _ =>
      }

    /** After a create whose call failed: whether it landed, by this commit's transaction ID */
    def verify(): Step[Option[Committed]] =
      pending match
        case None =>
          Step.Done(None)
        case Some(v) =>
          Step.ListDir(
            plan.layout.logDir,
            names =>
              if !names.contains(commitName(v)) then
                Step.Done(None)
              else
                Step.Fetch(
                  plan.layout.commitPath(v),
                  b =>
                    if String(b, StandardCharsets.UTF_8).contains(txnId) then
                      landed = Some(v)
                      Step.Done(Some(Committed(v)))
                    else
                      Step.Done(None)
                )
          )

    /**
      * Writes a checkpoint when the landed version is due one. The state is the loaded table plus
      * this commit when no other commit landed in between, and the log read again at that version
      * otherwise, so later commits never enter it.
      */
    override def afterCommit(): Step[Unit] =
      (landed, plan.base) match
        case (Some(v), Some(base)) if DeltaCheckpoint.isDue(v, base.metaData) =>
          val atVersion: Step[Option[(JSONObject, JSONObject, DeltaLog.LogState)]] =
            base.state match
              case Some(state) if v == base.version + 1 =>
                val next = state.copy()
                DeltaLog.actions(lastCommit, plan.layout.commitPath(v)).foreach(next.apply)
                Step.Done(Some((base.protocol, base.metaData, next)))
              case _ =>
                IcebergWrite.flatMap(load(plan.layout, Some(v), _ => true))(loaded =>
                  Step.Done(loaded.flatMap(s => s.state.map(st => (s.protocol, s.metaData, st))))
                )
          IcebergWrite.flatMap(atVersion) {
            case None =>
              Step.Done(())
            case Some((protocol, metaData, state)) =>
              val built = DeltaCheckpoint.build(
                protocol,
                metaData,
                state,
                System.currentTimeMillis()
              )
              Step.Create(
                plan.layout.checkpointPath(v),
                built.bytes,
                created =>
                  if created then
                    updateLastCheckpoint(v, built)
                  else
                    // Another writer checkpointed this version
                    Step.Done(())
              )
          }
        case _ =>
          Step.Done(())

    /** Points `_last_checkpoint` at `v`, unless it already names a newer checkpoint */
    private def updateLastCheckpoint(v: Long, built: DeltaCheckpoint.Built): Step[Unit] =
      def put(): Step[Unit] = Step.Put(
        plan.layout.lastCheckpointPath,
        DeltaCheckpoint.lastCheckpoint(v, built),
        () => Step.Done(())
      )
      Step.ListDir(
        plan.layout.logDir,
        names =>
          if !names.contains(DeltaCheckpoint.LastCheckpoint) then
            put()
          else
            Step.Fetch(
              plan.layout.lastCheckpointPath,
              b =>
                DeltaCheckpoint.lastCheckpointVersion(b) match
                  case Some(current) if current >= v =>
                    Step.Done(())
                  case _ =>
                    put()
            )
      )

    private def commitBytes(): Array[Byte] =
      val now     = System.currentTimeMillis()
      val actions = Seq.newBuilder[JSONObject]
      actions += JSONObject(Seq("commitInfo" -> commitInfo(now)))
      plan
        .created
        .foreach { (protocol, metaData) =>
          actions += JSONObject(Seq("protocol" -> protocol))
          actions += JSONObject(Seq("metaData" -> metaData))
        }
      removals.foreach { f =>
        actions +=
          JSONObject(
            Seq(
              "remove" ->
                JSONObject(
                  Seq(
                    "path"                 -> JSONString(f.path),
                    "deletionTimestamp"    -> JSONLong(now),
                    "dataChange"           -> JSONBoolean(true),
                    "extendedFileMetadata" -> JSONBoolean(true),
                    "partitionValues"      -> values(f.partitionValues.toSeq),
                    "size"                 -> JSONLong(f.size)
                  ) ++ f.deletionVector.map("deletionVector" -> _)
                )
            )
          )
      }
      files.foreach { f =>
        actions +=
          JSONObject(
            Seq(
              "add" ->
                JSONObject(
                  Seq(
                    "path"             -> JSONString(plan.layout.actionPath(f.path)),
                    "partitionValues"  -> values(f.partitionValues),
                    "size"             -> JSONLong(f.size),
                    "modificationTime" -> JSONLong(now),
                    "dataChange"       -> JSONBoolean(true),
                    "stats"            -> JSONString(f.stats)
                  )
                )
            )
          )
      }
      actions.result().map(_.toJSON).mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8)

    end commitBytes

    private def commitInfo(now: Long): JSONObject = JSONObject(
      Seq(
        "timestamp"           -> JSONLong(now),
        "operation"           -> JSONString("WRITE"),
        "operationParameters" ->
          JSONObject(
            Seq(
              "mode"        -> JSONString(plan.mode.toString),
              "partitionBy" ->
                JSONString(JSONArray(plan.tablePartitions.map(JSONString(_)).toIndexedSeq).toJSON)
            )
          ),
        "isBlindAppend" -> JSONBoolean(plan.mode == ParquetWriteMode.Append),
        "engineInfo"    -> JSONString("Uni"),
        "txnId"         -> JSONString(txnId)
      )
    )

  end CommitState

  private def values(kvs: Seq[(String, String)]): JSONObject = JSONObject(
    kvs.map { (k, v) =>
      k -> (
        if v == null then
          JSONNull()
        else
          JSONString(v)
      )
    }
  )

  // ---- Values ----

  /** Delta's string form of a partition value: null stays null */
  def partitionValue(v: Any): String =
    v match
      case null =>
        null
      case d: LocalDate =>
        d.toString
      case other =>
        other.toString

  /**
    * The `stats` JSON of a data file. Timestamps keep milliseconds, so a min is rounded down and a
    * max up: truncating a max would let engines skip a file that holds matching rows.
    */
  def statsJson(numRows: Long, columns: Seq[ColumnStats]): String =
    def section(pick: ColumnStats => Option[JSONValue]): Seq[(String, JSONValue)] = columns.flatMap(
      c => pick(c).map(c.name -> _)
    )
    val mins  = section(c => c.min.flatMap(statValue(_, roundUp = false)))
    val maxes = section(c => c.max.flatMap(statValue(_, roundUp = true)))
    val nulls = section(c => c.nulls.map(JSONLong(_)))
    JSONObject(
      Seq(
        "numRecords" -> JSONLong(numRows),
        "minValues"  -> JSONObject(mins),
        "maxValues"  -> JSONObject(maxes),
        "nullCount"  -> JSONObject(nulls)
      )
    ).toJSON

  private def statValue(v: Any, roundUp: Boolean): Option[JSONValue] =
    v match
      case i: Int =>
        Some(JSONLong(i))
      case l: Long =>
        Some(JSONLong(l))
      case s: Short =>
        Some(JSONLong(s))
      case b: Byte =>
        Some(JSONLong(b))
      case d: Double if !d.isNaN && !d.isInfinite =>
        Some(JSONDouble(d))
      case f: Float if !f.isNaN && !f.isInfinite =>
        Some(JSONDouble(f.toDouble))
      case s: String =>
        Some(JSONString(s))
      case d: LocalDate =>
        Some(JSONString(d.toString))
      case t: Instant =>
        val floor  = t.toEpochMilli
        val millis =
          if roundUp && t.getNano % 1000000 != 0 then
            floor + 1
          else
            floor
        Some(JSONString(utcMillis(millis)))
      case _ =>
        None

  /** `yyyy-MM-ddTHH:mm:ss.SSSZ` for epoch milliseconds */
  private def utcMillis(millis: Long): String =
    val day                              = LocalDate.ofEpochDay(Math.floorDiv(millis, 86400000L))
    val rest                             = Math.floorMod(millis, 86400000L)
    def pad(n: Long, width: Int): String =
      val s = n.toString
      s"${"0" * (width - s.length)}${s}"
    s"${day}T${pad(rest / 3600000L, 2)}:${pad(rest / 60000L % 60, 2)}:${pad(
        rest / 1000L % 60,
        2
      )}.${pad(rest % 1000L, 3)}Z"

  /**
    * A relative path as a URI path: bytes outside `A-Z a-z 0-9 - . _ ~ / =` are percent-encoded, so
    * a Hive-escaped folder such as `k=a%3Ab` is recorded as `k=a%253Ab`
    */
  def uriPath(path: String): String =
    val sb = StringBuilder()
    path
      .getBytes(StandardCharsets.UTF_8)
      .foreach { b =>
        val c = (b & 0xff).toChar
        if (c >= 'a' && c <= 'z') ||
          (c >= 'A' && c <= 'Z') ||
          (c >= '0' && c <= '9') || "-._~/=".indexOf(c) >= 0
        then
          sb.append(c)
        else
          sb.append('%')
          sb.append(Hex((b >> 4) & 0xf))
          sb.append(Hex(b & 0xf))
      }
    sb.result()

  private val Hex = "0123456789ABCDEF".toCharArray

end DeltaWrite
