package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.DatasetTarget
import wvlet.uni.cloud.parquet.DatasetWriterCore
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.log.LogSupport

import scala.collection.immutable.VectorMap
import scala.util.control.NonFatal

/**
  * Commits Parquet files that other writers, in this process or others, put under the root of an
  * unpartitioned Iceberg table. Open it before the files are written, since they need its
  * [[schema]], then commit them all as one snapshot:
  *
  * {{{
  * val c = Iceberg.newFileCommit("warehouse/sales", schema, options)
  * try
  *   val path = "data/part-0.parquet"
  *   val w    = Parquet.newBatchWriter(s"${c.root}${path}", c.schema)
  *   w.writeAll(batches)
  *   w.close()
  *   c.commit(Seq(IcebergDataFile.of(path, w)))
  * finally
  *   c.close()
  * }}}
  *
  * `Parquet.newBatchWriter` takes a local path. For a root in an object store, give it an output
  * stream of the store. It isn't checked that the files exist.
  *
  * It never deletes the files it is given: after a failed commit they are the caller's to delete,
  * and after an [[IcebergCommitUncertain]] they must stay.
  */
class IcebergFileCommit private[cloud] (target: DatasetTarget, plan: IcebergWrite.Plan)
    extends AutoCloseable
    with LogSupport:
  /** The schema to write the files with: the write's columns with the table's field IDs */
  def schema: ParquetSchema = plan.fileSchema

  /** The table's root, ending with a separator. Files are named relative to it */
  def root: String = target.rootName

  // A commit that was sent, until its outcome is known
  private var pending   = Option.empty[IcebergWrite.CommitState]
  private var committed = Option.empty[IcebergWrite.Committed]

  /**
    * Commits the files as one snapshot and returns its ID, or none when an append has no files. On
    * losing a race to another writer, it retries as the dataset writers do.
    *
    * Throws [[IcebergCommitUncertain]] when the commit may have landed; after any other failure it
    * has not. Calling it again never commits twice: it returns the snapshot of an earlier call that
    * landed, and tries again only after one that did not
    */
  def commit(files: Seq[IcebergDataFile]): Option[Long] = commit(files, None)

  /**
    * Commits the files as [[commit]] does, at most once for `id`, also when another process commits
    * the same write: each try first looks for `id` in the table version that it builds on, and
    * returns the snapshot that has it, whose files count. Throws [[IcebergCommitUncertain]] when
    * snapshots made since [[IcebergCommitId.sinceSequence]] have expired, as one of them may have
    * been this commit. After any other failure it isn't in the table, but another process that
    * sends it may still land it
    */
  def commit(files: Seq[IcebergDataFile], id: IcebergCommitId): Option[Long] = commit(
    files,
    Some(id)
  )

  /**
    * An ID for the commit of these files, which another process can go on with. Make it before the
    * first call of [[commit]], and store it before that too. `key` names the property of the
    * snapshot's summary that keeps `value`, such as `my-app.write-id`
    */
  def newCommitId(key: String, value: String): IcebergCommitId =
    val base = plan.base.map(_.metadata)
    IcebergCommitId(
      key,
      value,
      base.flatMap(IcebergWrite.tableUuid),
      base.map(IcebergWrite.lastSequence).getOrElse(0L)
    )

  private def commit(files: Seq[IcebergDataFile], id: Option[IcebergCommitId]): Option[Long] =
    val earlier = landed()
    if earlier.isDefined then
      earlier
    else
      checkFiles(files)
      if files.isEmpty && plan.base.isDefined && plan.removal == IcebergWrite.Removal.Keep then
        None
      else
        run(files, id)

  private def run(files: Seq[IcebergDataFile], id: Option[IcebergCommitId]): Option[Long] =
    val c = IcebergWrite.CommitState(
      plan,
      files
        .map(f =>
          IcebergWrite.DataFile(
            localPath(f.path),
            VectorMap.empty,
            f.numRows,
            f.sizeInBytes,
            f.splitOffsets,
            f.columns
          )
        )
        .toIndexedSeq,
      id = id
    )
    pending = Some(c)
    try
      landedAs(c, steps(c.run()))
    catch
      case e: IcebergCommitUncertain =>
        throw e
      case NonFatal(e) =>
        if !c.mayHaveCommitted then
          discard(c)
          throw e
        val found =
          try
            landed()
          catch
            case v: IcebergCommitUncertain =>
              e.addSuppressed(v)
              throw IcebergCommitUncertain(root, e)
        if found.isEmpty then
          throw e
    committed.map(_.snapshotId)

  end run

  /**
    * Looks for the snapshot of [[commit]] in the table, such as after an
    * [[IcebergCommitUncertain]]: its ID, or none when it didn't land and can't anymore. Throws
    * [[IcebergCommitUncertain]] while that isn't known
    */
  def landed(): Option[Long] =
    pending.foreach { c =>
      val found =
        try
          steps(c.verify())
        catch
          case e: IcebergCommitUncertain =>
            throw e
          case NonFatal(e) =>
            throw IcebergCommitUncertain(root, e)
      found match
        case Some(done) =>
          landedAs(c, done)
        case None =>
          discard(c)
    }
    committed.map(_.snapshotId)

  /** Closes the store that this opened. It doesn't commit */
  override def close(): Unit = target.closeStore()

  private def steps[A](step: IcebergWrite.Step[A]): A = DatasetWriterCore.runStepsSync(target, step)

  private def landedAs(state: IcebergWrite.CommitState, c: IcebergWrite.Committed): Unit =
    committed = Some(c)
    pending = None
    deleteAll(state.unusedFiles)
    // Readers find the newest version without the hint, so its failure isn't the commit's
    try
      IcebergWrite
        .hint(plan.layout, c)
        .foreach((path, bytes) =>
          DatasetWriterCore.runSync(
            target,
            DatasetWriterCore.RootAction.Replace(path, bytes, s"Failed to write ${path}")
          )
        )
    catch
      case NonFatal(e) =>
        warn(s"Committed snapshot ${c.snapshotId} to ${root}: ${e.getMessage}")

  /** Deletes the manifests of a commit that didn't land */
  private def discard(c: IcebergWrite.CommitState): Unit =
    pending = None
    deleteAll(c.writtenFiles)

  private def deleteAll(paths: Seq[String]): Unit = paths.foreach { path =>
    try
      DatasetWriterCore.runSync(
        target,
        DatasetWriterCore.RootAction.Delete(path, s"Failed to delete ${path}")
      )
    catch
      case NonFatal(e) =>
        warn(e.getMessage)
  }

  private def localPath(path: String): String =
    val sep = target.rootName.last
    s"${root}${path.replace('/', sep)}"

  private def checkFiles(files: Seq[IcebergDataFile]): Unit =
    val ids = schema.columns.filter(_.maxRepetitionLevel == 0).flatMap(_.fieldId).toSet
    files.foreach { f =>
      val segments = f.path.split("/", -1)
      if f.path.contains('\\') || segments.length < 2 ||
        segments.head == IcebergTable.MetadataDir ||
        segments.exists(s => s.isEmpty || s == "." || s == "..")
      then
        throw IllegalArgumentException(
          s"A data file's path is relative to the table's root and in a folder other than ${IcebergTable
              .MetadataDir}, such as data/part-0.parquet: ${f.path}"
        )
      if f.columns.map(_.fieldId).toSet != ids then
        throw ParquetException(
          s"${f.path} wasn't written with the schema of this write to ${root}: its field IDs are ${f
              .columns
              .map(_.fieldId)
              .sorted
              .mkString(", ")}, not ${ids.toSeq.sorted.mkString(", ")}"
        )
    }
    files
      .groupBy(_.path)
      .collectFirst {
        case (path, fs) if fs.size > 1 =>
          path
      }
      .foreach(p => throw IllegalArgumentException(s"The data file ${p} is given twice"))

end IcebergFileCommit

/**
  * A commit that failed in a way that may still have landed it, with no answer yet from the table.
  * Its files must stay. [[IcebergFileCommit.landed]] asks again
  */
class IcebergCommitUncertain(root: String, cause: Throwable)
    extends ParquetException(
      s"The commit to ${root} failed, and whether it landed isn't known, so its files are kept: ${cause
          .getMessage}",
      cause
    )
