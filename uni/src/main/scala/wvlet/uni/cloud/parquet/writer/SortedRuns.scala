package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ColumnBatch

import scala.collection.mutable

/**
  * Sorts column batches of any total size: rows are held in memory up to `maxBytes`, and past that,
  * written as sorted runs that are merged at the end. `Run` is where a run was written.
  *
  * @param writeRun
  *   writes sorted batches as one run
  * @param readRun
  *   reads a run's batches back in order, with the same columns
  * @param emit
  *   takes the sorted rows, in batches
  */
private[cloud] final class SortedRuns[Run](
    sort: DatasetSort,
    maxBytes: Long,
    writeRun: Iterator[ColumnBatch] => Run,
    readRun: Run => Iterator[ColumnBatch],
    emit: ColumnBatch => Unit
):
  import SortedRuns.*

  private val held      = mutable.ArrayBuffer.empty[ColumnBatch]
  private var heldBytes = 0L
  private val runs      = mutable.ArrayBuffer.empty[Run]

  /** Adds rows, with the columns in file schema order. The batch's arrays are copied. */
  def add(batch: ColumnBatch): Unit =
    // In slices, so one large batch doesn't pass the budget by much
    var from = 0
    while from < batch.numRows do
      val n     = math.min(batch.numRows - from, BatchRows)
      val slice = VectorGather.take(batch, Array.range(from, from + n), n)
      held += slice
      heldBytes += DatasetSort.estimatedBytes(slice)
      from += n
      if heldBytes >= maxBytes then
        runs += writeRun(takeHeld())

  /** Passes every added row to `emit` in sort order */
  def finish(): Unit =
    if runs.isEmpty then
      takeHeld().foreach(emit)
    else
      if held.nonEmpty then
        runs += writeRun(takeHeld())
      merge(runs.toSeq.map(readRun))

  /** The held rows in sort order, which are no longer held */
  private def takeHeld(): Iterator[ColumnBatch] =
    if held.isEmpty then
      Iterator.empty
    else
      val all = VectorGather.concat(held.toSeq)
      held.clear()
      heldBytes = 0L
      sort
        .order(i => sort.keysOf(all.columns, i), all.numRows)
        .grouped(BatchRows)
        .map(rows => VectorGather.take(all, rows, rows.length))

  private def merge(inputs: Seq[Iterator[ColumnBatch]]): Unit =
    val cursors = inputs.zipWithIndex.map((batches, i) => Cursor(i, batches)).filter(_.advance())
    // The least row first; equal rows in the order of their runs
    val queue = mutable
      .PriorityQueue
      .empty[Cursor](using
        (a, b) =>
          val c = sort.compare(b.keys, a.keys)
          if c != 0 then
            c
          else
            Integer.compare(b.index, a.index)
      )
    queue ++= cursors
    // The next output batch: the rows picked from each input batch, and the order they came in
    val parts         = mutable.ArrayBuffer.empty[Part]
    val order         = mutable.ArrayBuffer.empty[(Part, Int)]
    def flush(): Unit =
      if order.nonEmpty then
        val starts = parts.scanLeft(0)(_ + _.rows.size)
        parts.zip(starts).foreach((p, s) => p.start = s)
        val all = VectorGather.concat(
          parts.toSeq.map(p => VectorGather.take(p.batch, p.rows.toArray, p.rows.size))
        )
        val rows = order.map((p, i) => p.start + i).toArray
        cursors.foreach(_.part = null)
        parts.clear()
        order.clear()
        emit(VectorGather.take(all, rows, rows.length))
    while queue.nonEmpty do
      val c = queue.dequeue()
      if c.part == null then
        c.part = Part(c.batch)
        parts += c.part
      order += c.part -> c.part.rows.size
      c.part.rows += c.row
      if c.advance() then
        queue += c
      if order.size >= BatchRows then
        flush()
    flush()

  end merge

  /** A run's next row */
  private final class Cursor(val index: Int, batches: Iterator[ColumnBatch]):
    var batch: ColumnBatch = null
    var row: Int           = -1
    var keys: Array[Any]   = null
    // The rows taken from `batch` for the next output batch
    var part: Part = null

    /** Moves to the next row; false after the last one */
    def advance(): Boolean =
      row += 1
      while (batch == null || row >= batch.numRows) && batches.hasNext do
        batch = batches.next()
        part = null
        row = 0
      val found = batch != null && row < batch.numRows
      if found then
        keys = sort.keysOf(batch.columns, row)
      found

end SortedRuns

private[cloud] object SortedRuns:
  private val BatchRows = 8192

  private final class Part(val batch: ColumnBatch):
    val rows  = mutable.ArrayBuffer.empty[Int]
    var start = 0

end SortedRuns
