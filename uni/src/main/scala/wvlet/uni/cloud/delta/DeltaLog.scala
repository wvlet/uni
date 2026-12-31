package wvlet.uni.cloud.delta

import wvlet.uni.cloud.parquet.*

import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.json.JSONParseException
import wvlet.uni.cloud.parquet.ParquetDataset.Listed
import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.cloud.parquet.format.TimeUnit
import wvlet.uni.util.CollisionSafeMap

import java.nio.charset.StandardCharsets
import scala.collection.mutable
import scala.util.control.NonFatal

/**
  * Reads the transaction log of a Delta Lake table: `_delta_log/` under the table root holds one
  * JSON file of actions per commit, and Parquet checkpoints that fold the log up to a version.
  *
  * Reading is split in two, so the sync and async readers share it: [[plan]] picks the log files a
  * version needs from a listing, and [[replay]] turns their bytes into the table's live files.
  */
private[cloud] object DeltaLog:
  val LogDir = "_delta_log"

  private val ColumnMapping = "columnMapping"

  /**
    * A live data file: its path as the log records it, partition values (null for null), size, and
    * its deletion vector descriptor, which a `remove` of the file must repeat. `numRecords` is the
    * file's row count, deleted rows included, read only for a file with a deletion vector. `stats`
    * is the statistics JSON, see [[DeltaStats]].
    */
  case class AddFile(
      path: String,
      partitionValues: Map[String, String],
      size: Long,
      deletionVector: Option[JSONObject] = None,
      numRecords: Option[Long] = None,
      stats: Option[String] = None
  )

  /** The table at one version, with its `protocol` and `metaData` actions */
  case class Snapshot(
      version: Long,
      files: IndexedSeq[AddFile],
      schema: JSONObject,
      partitionColumns: IndexedSeq[String],
      protocol: JSONObject,
      metaData: JSONObject,
      state: Option[LogState] = None,
      columnMapping: DeltaColumns.Mode = DeltaColumns.Mode.None
  )

  /**
    * The whole actions a checkpoint repeats, kept only when a writer loads the log. Files are keyed
    * by path and deletion vector, as the protocol reconciles them.
    */
  final class LogState private (
      val adds: mutable.LinkedHashMap[(String, String), JSONObject],
      val removes: mutable.LinkedHashMap[(String, String), JSONObject],
      val txns: mutable.LinkedHashMap[String, JSONObject]
  ):
    def this() = this(
      mutable.LinkedHashMap.empty,
      mutable.LinkedHashMap.empty,
      mutable.LinkedHashMap.empty
    )

    def copy(): LogState = LogState(adds.clone(), removes.clone(), txns.clone())

    /** Applies one action of a commit; other actions are ignored */
    def apply(action: JSONObject): Unit = applyAction(action, checkpoint = false)

    /** Applies one row of a checkpoint, whose removes are tombstones that never cancel an add */
    def applyCheckpoint(action: JSONObject): Unit = applyAction(action, checkpoint = true)

    private def applyAction(action: JSONObject, checkpoint: Boolean): Unit = action
      .v
      .foreach {
        case ("add", a: JSONObject) =>
          val k = fileKey(a)
          removes.remove(k)
          adds(k) = a
        case ("remove", r: JSONObject) =>
          val k = fileKey(r)
          if !checkpoint then
            adds.remove(k)
          if !adds.contains(k) then
            removes(k) = r
        case ("txn", t: JSONObject) =>
          t.get("appId") match
            case Some(JSONString(id)) =>
              txns(id) = t
            case _ =>
        case _ =>
      }

  end LogState

  /** A file's identity in the log: its path, and the unique ID of its deletion vector */
  private def fileKey(a: JSONObject): (String, String) =
    val path =
      a.get("path") match
        case Some(JSONString(p)) =>
          p
        case _ =>
          ""
    (path, deletionVector(a).map(uniqueId).getOrElse(""))

  /** The log files a read of `version` needs: a checkpoint (maybe in parts), then later commits */
  case class LogPlan(version: Long, checkpoint: Seq[Listed], commits: Seq[Listed]):
    def files: Seq[Listed] = checkpoint ++ commits

  /**
    * A log's files for a read: `bytes` holds those of `plan.files` in order. The checkpoint of
    * `plan` includes the sidecar files that a v2 checkpoint refers to.
    */
  case class Fetched(plan: LogPlan, bytes: Seq[Array[Byte]])

  /**
    * Reader features that both reads and writes support: Uni applies them, or they don't change
    * which rows or columns a read returns
    */
  val SupportedReaderFeatures = Set(
    "deletionVectors",
    "timestampNtz",
    "vacuumProtocolCheck",
    // Changed column types show in the file footers: numeric widening applies, anything else fails
    "typeWidening",
    "typeWidening-preview"
  )

  val CommitFile             = """(\d{20})\.json""".r
  private val CheckpointFile = """(\d{20})\.checkpoint\.parquet""".r
  private val CheckpointPart = """(\d{20})\.checkpoint\.(\d{10})\.(\d{10})\.parquet""".r

  private val UuidCheckpoint = """(\d{20})\.checkpoint\.[0-9a-fA-F-]{36}\.(?:json|parquet)""".r
  private val Sidecars       = "_sidecars"

  /** Features that reads support and writes refuse */
  private val ReadOnlyFeatures = Set(ColumnMapping, "v2Checkpoint")

  /** Whether a listing below a root has a `_delta_log/` folder directly under it */
  def isTable(listed: Seq[Listed]): Boolean = listed.exists(l =>
    l.segments.size == 2 && l.segments.head == LogDir
  )

  def plan(tableRoot: String, listed: Seq[Listed], version: Option[Long]): LogPlan =
    val log     = listed.filter(l => l.segments.size == 2 && l.segments.head == LogDir)
    val commits = mutable.TreeMap.empty[Long, Listed]
    val single  = mutable.TreeMap.empty[Long, Listed]
    val parts   = mutable.TreeMap.empty[(Long, Int), mutable.TreeMap[Int, Listed]]
    val uuids   = mutable.TreeMap.empty[Long, Listed]
    log.foreach { l =>
      l.segments.last match
        case CommitFile(v) =>
          commits(v.toLong) = l
        case CheckpointFile(v) =>
          single(v.toLong) = l
        case CheckpointPart(v, part, n) =>
          parts.getOrElseUpdate((v.toLong, n.toInt), mutable.TreeMap.empty)(part.toInt) = l
        case UuidCheckpoint(v) =>
          uuids(v.toLong) = l
        case _ =>
        // _last_checkpoint, compacted logs, and CRC files
    }
    // A multi-part checkpoint counts only when every part is listed
    val checkpoints = mutable.TreeMap.empty[Long, Seq[Listed]]
    // Checkpoints of one version hold the same state; one without sidecars needs fewer requests
    uuids.foreach((v, l) => checkpoints(v) = Seq(l))
    val whole = mutable.Set.empty[Long]
    parts.foreach { case ((v, n), ps) =>
      if ps.size == n && ps.keySet == (1 to n).toSet && !whole.contains(v) then
        checkpoints(v) = ps.values.toSeq
        whole += v
    }
    single.foreach((v, l) => checkpoints(v) = Seq(l))
    if commits.isEmpty && checkpoints.isEmpty then
      throw ParquetException(s"No commits found in ${tableRoot}${LogDir}/")

    val latest = (commits.keys ++ checkpoints.keys).max
    val target = version.getOrElse(latest)

    // Commits after `from` up to `to` are all listed
    def chained(from: Long, to: Long): Boolean = (from + 1 to to).forall(commits.contains)
    // Ways to start: a checkpoint, or commit 0 (an empty table before it)
    val starts: Seq[(Long, Seq[Listed])] =
      checkpoints.toSeq ++ (
        if commits.contains(0) then
          Seq((-1L, Seq.empty))
        else
          Seq.empty
      )
    val readable      = starts.filter((s, _) => chained(s, latest))
    def range: String =
      if readable.isEmpty then
        "none"
      else
        s"${math.max(readable.map(_._1).min, 0)} to ${latest}"
    if target < 0 || target > latest then
      throw ParquetException(
        s"Version ${target} of ${tableRoot} doesn't exist: the readable versions are ${range}"
      )
    starts.filter((s, _) => s <= target && chained(s, target)).maxByOption(_._1) match
      case Some((start, cp)) =>
        LogPlan(target, cp, (start + 1 to target).map(commits))
      case None =>
        throw ParquetException(
          s"Version ${target} of ${tableRoot} can't be read: the log no longer has its commits. The readable versions are ${range}"
        )

  end plan

  /**
    * Replays the log: the checkpoint's actions, then each commit's in order. `fetched` holds the
    * bytes of `plan.files`, in the same order.
    */
  def replay(tableRoot: String, plan: LogPlan, fetched: Seq[Array[Byte]]): Snapshot = replay(
    tableRoot,
    plan,
    fetched,
    forWrite = false
  )

  /** With `forWrite`, the protocol is left for the writer to check */
  def replay(
      tableRoot: String,
      plan: LogPlan,
      fetched: Seq[Array[Byte]],
      forWrite: Boolean
  ): Snapshot =
    val live                         = mutable.LinkedHashMap.empty[(String, String), AddFile]
    var metaData: Option[JSONObject] = None
    var protocol: Option[JSONObject] = None

    def apply(action: JSONObject, source: String, checkpoint: Boolean): Unit = action
      .v
      .foreach {
        case ("add", a: JSONObject) =>
          val dv   = deletionVector(a)
          val path = string(a, "path", source)
          live(fileKey(a)) = AddFile(
            path,
            partitionValues(a),
            long(a, "size"),
            dv,
            dv.flatMap(_ => numRecords(a)),
            a.get("stats")
              .collect { case JSONString(s) =>
                s
              }
          )
        // A checkpoint's removes are tombstones for VACUUM; its adds alone are the live files
        case ("remove", r: JSONObject) if !checkpoint =>
          live.remove(fileKey(r))
        case ("metaData", m: JSONObject) =>
          metaData = Some(m)
        case ("protocol", p: JSONObject) =>
          protocol = Some(p)
        case _ =>
        // commitInfo, txn, cdc, domainMetadata, and nulls of absent checkpoint columns
      }

    val (cpBytes, commitBytes) = fetched.splitAt(plan.checkpoint.size)
    plan
      .checkpoint
      .zip(cpBytes)
      .foreach { (l, bytes) =>
        checkpointActions(l, bytes, "protocol", "metaData", "add", "remove", "sidecar") { action =>
          // Without its sidecars, a checkpoint would look like a table with fewer files
          if sidecar(l, action).exists(s => !plan.checkpoint.exists(_.path == s.path)) then
            throw ParquetException(
              "it keeps its files in sidecars (v2Checkpoint), which Uni reads but doesn't write"
            )
          apply(action, l.path, checkpoint = true)
        }
      }
    plan
      .commits
      .zip(commitBytes)
      .foreach((l, bytes) => actions(bytes, l.path).foreach(apply(_, l.path, checkpoint = false)))

    val p = protocol.getOrElse(
      throw ParquetException(s"${tableRoot}${LogDir}/ has no protocol action")
    )
    val m = metaData.getOrElse(
      throw ParquetException(s"${tableRoot}${LogDir}/ has no metaData action")
    )
    // A writer refuses column mapping with the other features it doesn't write
    val mapping =
      if forWrite then
        DeltaColumns.Mode.None
      else
        checkProtocol(tableRoot, p)
        columnMapping(tableRoot, p, m)
    val schemaString = string(m, "schemaString", tableRoot)
    val schema       =
      JSON.parse(schemaString) match
        case o: JSONObject =>
          o
        case _ =>
          throw ParquetException(s"The schema of ${tableRoot} isn't a JSON object")
    val partitionColumns =
      m.get("partitionColumns") match
        case Some(JSONArray(vs)) =>
          vs.collect { case JSONString(s) =>
            s
          }
        case _ =>
          IndexedSeq.empty
    Snapshot(
      plan.version,
      live.values.toIndexedSeq,
      schema,
      partitionColumns,
      p,
      m,
      columnMapping = mapping
    )

  end replay

  /** The sidecar files that the v2 checkpoints of a plan refer to, given the checkpoints' bytes */
  def sidecars(plan: LogPlan, checkpointBytes: Seq[Array[Byte]]): Seq[Listed] = plan
    .checkpoint
    .zip(checkpointBytes)
    .flatMap { (l, bytes) =>
      val found = Seq.newBuilder[Listed]
      checkpointActions(l, bytes, "sidecar")(found ++= sidecar(l, _))
      found.result()
    }

  /** The sidecar file an action of the checkpoint `l` refers to */
  private def sidecar(l: Listed, action: JSONObject): Option[Listed] = action
    .get("sidecar")
    .collect { case s: JSONObject =>
      // Always in this folder, though the path may be given in full. It is URI-encoded.
      val name = ParquetDataset.unescape(string(s, "path", l.path).split('/').last)
      if name.isEmpty || name.contains('/') || ParquetDataset.hasDotSegment(name) then
        throw ParquetException(s"it refers to the sidecar ${name}")
      val folder = l.path.substring(0, l.path.length - l.segments.last.length)
      Listed(s"${folder}${Sidecars}/${name}", long(s, "sizeInBytes"), Seq(LogDir, Sidecars, name))
    }

  /**
    * Passes each row of a checkpoint file to `f`, with the columns of `kinds` that the file has.
    * Page CRCs are always checked: damage would change which files are live, and a writer would
    * copy it into the next checkpoint.
    */
  private def checkpointActions(l: Listed, bytes: Array[Byte], kinds: String*)(
      f: JSONObject => Unit
  ): Unit =
    try
      if l.segments.last.endsWith(".json") then
        actions(bytes, l.path).filter(a => kinds.exists(a.get(_).isDefined)).foreach(f)
      else
        val file = Parquet.open(bytes)
        try
          val cols = kinds.filter(file.schema.field(_).isDefined)
          if cols.nonEmpty then
            file
              .readJson(ParquetReadOptions.default.withVerifyChecksums(true).withColumns(cols*))
              .foreach(f)
        finally
          file.close()
    catch
      case e: (ParquetException | JSONParseException) =>
        throw ParquetException(s"Can't read the Delta checkpoint ${l.path}: ${e.getMessage}", e)

  /** The whole file and `txn` actions of `plan.files`, for a checkpoint; `fetched` as in replay */
  def logState(plan: LogPlan, fetched: Seq[Array[Byte]]): LogState =
    val state                  = LogState()
    val (cpBytes, commitBytes) = fetched.splitAt(plan.checkpoint.size)
    plan
      .checkpoint
      .zip(cpBytes)
      .foreach((l, bytes) =>
        checkpointActions(l, bytes, "add", "remove", "txn")(state.applyCheckpoint)
      )
    plan.commits.zip(commitBytes).foreach((l, bytes) => actions(bytes, l.path).foreach(state.apply))
    state

  /**
    * The deletion vector descriptor of an `add` or `remove`, without the nulls a checkpoint fills
    * absent fields with
    */
  def deletionVector(action: JSONObject): Option[JSONObject] =
    action.get("deletionVector") match
      case Some(JSONObject(kvs)) =>
        Some(JSONObject(kvs.filter((_, v) => !v.isInstanceOf[JSONNull])))
      case _ =>
        None

  /** The row count in the statistics of an `add`, which are optional: None if they don't parse */
  private def numRecords(add: JSONObject): Option[Long] =
    add.get("stats") match
      case Some(JSONString(s)) =>
        try
          JSON.parse(s) match
            case o: JSONObject =>
              Some(long(o, "numRecords")).filter(_ >= 0)
            case _ =>
              None
        catch
          case NonFatal(_) =>
            None
      case _ =>
        None

  /** `storageType` + `pathOrInlineDv`, then `@offset` when the descriptor has one */
  def uniqueId(dv: JSONObject): String =
    def field(key: String): String =
      dv.get(key) match
        case Some(JSONString(s)) =>
          s
        case Some(JSONLong(v)) =>
          v.toString
        case Some(JSONDouble(v)) =>
          v.toLong.toString
        case _ =>
          ""
    val offset = field("offset")
    val id     = s"${field("storageType")}${field("pathOrInlineDv")}"
    if offset.isEmpty then
      id
    else
      s"${id}@${offset}"

  private def checkProtocol(tableRoot: String, p: JSONObject): Unit =
    long(p, "minReaderVersion") match
      case 1 | 2 =>
      case 3     =>
        val unknown = readerFeatures(p).filterNot(f =>
          SupportedReaderFeatures.contains(f) || ReadOnlyFeatures.contains(f)
        )
        if unknown.nonEmpty then
          unsupported(tableRoot, unknown.mkString(", "))
      case v =>
        throw ParquetException(
          s"${tableRoot} needs Delta reader version ${v}; Uni reads versions 1 to 3"
        )

  private def readerFeatures(p: JSONObject): IndexedSeq[String] =
    p.get("readerFeatures") match
      case Some(JSONArray(vs)) =>
        vs.collect { case JSONString(s) =>
            s
          }
          .toIndexedSeq
      case _ =>
        IndexedSeq.empty

  /** The table's column mapping, a property that counts only when the protocol has the feature */
  private def columnMapping(tableRoot: String, p: JSONObject, m: JSONObject): DeltaColumns.Mode =
    val supported = long(p, "minReaderVersion") == 2 || readerFeatures(p).contains(ColumnMapping)
    val mode      = m
      .get("configuration")
      .collect { case o: JSONObject =>
        o
      }
      .flatMap(_.get("delta.columnMapping.mode"))
      .collect {
        case JSONString(s) if supported =>
          s
      }
    mode match
      case None | Some("none") =>
        DeltaColumns.Mode.None
      case Some("name") =>
        DeltaColumns.Mode.Name
      case Some("id") =>
        DeltaColumns.Mode.Id
      case Some(other) =>
        unsupported(tableRoot, s"columnMapping mode ${other}")

  private def unsupported(tableRoot: String, features: String): Nothing =
    throw ParquetException(
      s"${tableRoot} uses Delta reader features that Uni doesn't support: ${features}"
    )

  /** The actions of a commit file, one JSON object per line */
  def actions(bytes: Array[Byte], source: String): Seq[JSONObject] =
    String(bytes, StandardCharsets.UTF_8)
      .split('\n')
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { line =>
        JSON.parse(line) match
          case o: JSONObject =>
            o
          case other =>
            throw ParquetException(s"${source} has a line that isn't a JSON object: ${line}")
      }
      .toSeq

  def partitionValues(a: JSONObject): Map[String, String] =
    a.get("partitionValues") match
      case Some(JSONObject(kvs)) =>
        CollisionSafeMap.from(
          kvs.map {
            case (k, JSONString(s)) if s.nonEmpty =>
              k -> s
            case (k, _) =>
              // The protocol stores null, and an empty string means null too
              k -> null
          }
        )
      case _ =>
        Map.empty

  private def string(o: JSONObject, key: String, source: String): String =
    o.get(key) match
      case Some(JSONString(s)) =>
        s
      case _ =>
        throw ParquetException(s"A Delta action in ${source} has no ${key}: ${o.toJSON}")

  private def long(o: JSONObject, key: String): Long =
    o.get(key) match
      case Some(JSONLong(v)) =>
        v
      case Some(JSONDouble(v)) =>
        v.toLong
      case Some(JSONString(s)) if s.toLongOption.isDefined =>
        s.toLong
      case _ =>
        -1L

  // ---- The Delta schema ----

  /** The Parquet type a partition column of this Delta type reads as, if one fits exactly */
  def partitionType(deltaType: JSONValue): Option[ParquetType.Primitive] =
    deltaType match
      case JSONString("string") =>
        Some(ParquetType.STRING)
      case JSONString("byte" | "short" | "integer") =>
        Some(ParquetType.INT32)
      case JSONString("long") =>
        Some(ParquetType.INT64)
      case JSONString("date") =>
        Some(ParquetType.DATE)
      case _ =>
        None

  /** The top-level fields of a Delta schema, as name, type, and nullability */
  def fields(schema: JSONObject): IndexedSeq[(String, JSONValue, Boolean)] =
    schema.get("fields") match
      case Some(JSONArray(fs)) =>
        fs.collect { case f: JSONObject =>
          (
            f.get("name")
              .collect { case JSONString(s) =>
                s
              }
              .getOrElse(""),
            f.get("type").getOrElse(JSONNull()),
            !f.get("nullable").contains(JSONBoolean(false))
          )
        }
      case _ =>
        IndexedSeq.empty

  /** Columns for a Delta schema's fields, for the schema of a table without files */
  def columns(fields: Seq[(String, JSONValue, Boolean)]): Seq[ParquetColumn] = fields.map {
    (name, tpe, nullable) =>
      ParquetColumn(name, typeOf(name, tpe), repetition(nullable))
  }

  private def repetition(nullable: Boolean): Repetition =
    if nullable then
      Repetition.OPTIONAL
    else
      Repetition.REQUIRED

  private val DecimalType = """decimal\(\s*(\d+)\s*,\s*(\d+)\s*\)""".r

  private def typeOf(name: String, t: JSONValue): ParquetType =
    t match
      case JSONString(s) =>
        s match
          case "boolean" =>
            ParquetType.BOOLEAN
          case "byte" =>
            ParquetType.INT8
          case "short" =>
            ParquetType.INT16
          case "integer" =>
            ParquetType.INT32
          case "long" =>
            ParquetType.INT64
          case "float" =>
            ParquetType.FLOAT
          case "double" =>
            ParquetType.DOUBLE
          case "string" =>
            ParquetType.STRING
          case "binary" =>
            ParquetType.BINARY
          case "date" =>
            ParquetType.DATE
          case "timestamp" =>
            ParquetType.TIMESTAMP_MICROS
          case "timestamp_ntz" =>
            ParquetType.Primitive(
              PhysicalType.INT64,
              Some(LogicalType.Timestamp(false, TimeUnit.MICROS))
            )
          case DecimalType(p, sc) =>
            ParquetType.decimal(p.toInt, sc.toInt)
          case other =>
            throw ParquetException(s"Column ${name} has the unsupported Delta type ${other}")
      case o: JSONObject =>
        o.get("type") match
          case Some(JSONString("struct")) =>
            ParquetType.Struct(columns(fields(o)))
          case Some(JSONString("array")) =>
            ParquetType.ListOf(
              typeOf(name, o.get("elementType").getOrElse(JSONNull())),
              !o.get("containsNull").contains(JSONBoolean(false))
            )
          case Some(JSONString("map")) =>
            ParquetType.MapOf(
              typeOf(name, o.get("keyType").getOrElse(JSONNull())),
              typeOf(name, o.get("valueType").getOrElse(JSONNull())),
              !o.get("valueContainsNull").contains(JSONBoolean(false))
            )
          case _ =>
            throw ParquetException(s"Column ${name} has the unsupported Delta type ${o.toJSON}")
      case other =>
        throw ParquetException(s"Column ${name} has the unsupported Delta type ${other.toJSON}")

end DeltaLog
