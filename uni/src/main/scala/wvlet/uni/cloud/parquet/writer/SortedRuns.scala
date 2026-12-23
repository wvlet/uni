package wvlet.uni.cloud.parquet.writer

import wvlet.uni.cloud.parquet.ColumnBatch

import scala.collection.mutable

/**
  * Sorts column batches of any total size: rows are held in memory up to `maxBytes`, and past that,
  * written as sorted runs that are merged at the end, at most [[SortedRuns.MaxFanIn]] at a time.
  * `Run` is where a run was written.
  *
  * @param writeRun
  *   writes sorted batches as one run
  * @param readRun
  *   reads a run's batches back in order, with the same columns, in small batches
  * @param deleteRun
  *   deletes a run that was read to its end
  * @param emit
  *   takes the sorted rows, in batches
  */
private[cloud] final class SortedRuns[Run](
    sort: DatasetSort,
    maxBytes: Long,
    writeRun: Iterator[ColumnBatch] => Run,
    readRun: Run => Iterator[ColumnBatch],
    deleteRun: Run => Unit,
    emit: ColumnBatch => Unit
):
  import SortedRuns.*

  // Held rows are joined into arrays with Int offsets
  private val budget    = math.min(maxBytes, MaxHeldBytes)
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
      if heldBytes >= budget then
        runs += writeRun(takeHeld())

  /** Passes every added row to `emit` in sort order */
  def finish(): Unit =
    if runs.isEmpty then
      takeHeld().foreach(emit)
    else
      if held.nonEmpty then
        runs += writeRun(takeHeld())
      while runs.size > MaxFanIn do
        val group = runs.take(MaxFanIn).toSeq
        runs.remove(0, MaxFanIn)
        runs += writeRun(Merge(group.map(readRun)))
        group.foreach(deleteRun)
      Merge(runs.toSeq.map(readRun)).foreach(emit)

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

  /** The rows of sorted inputs in sort order */
  private final class Merge(inputs: Seq[Iterator[ColumnBatch]]) extends Iterator[ColumnBatch]:
    // The least row first; equal rows in the order of their runs
    private val queue = mutable
      .PriorityQueue
      .empty[Cursor](using
        (a, b) =>
          val c = sort.compare(b.keys, a.keys)
          if c != 0 then
            c
          else
            Integer.compare(b.index, a.index)
      )

    queue ++= inputs.zipWithIndex.map((batches, i) => Cursor(i, batches)).filter(_.advance())

    def hasNext: Boolean = queue.nonEmpty

    def next(): ColumnBatch =
      // The rows picked from each input batch, and the order they came in
      val parts = mutable.ArrayBuffer.empty[Part]
      val order = mutable.ArrayBuffer.empty[(Part, Int)]
      while queue.nonEmpty && order.size < BatchRows do
        val c = queue.dequeue()
        if c.part == null then
          c.part = Part(c.batch)
          parts += c.part
        order += c.part -> c.part.rows.size
        c.part.rows += c.row
        if c.advance() then
          queue += c
      var start = 0
      parts.foreach { p =>
        p.start = start
        start += p.rows.size
      }
      queue.foreach(_.part = null)
      val all = VectorGather.concat(
        parts.toSeq.map(p => VectorGather.take(p.batch, p.rows.toArray, p.rows.size))
      )
      val rows = order.map((p, i) => p.start + i).toArray
      VectorGather.take(all, rows, rows.length)

  end Merge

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
  /** The rows in a batch of sorted rows */
  val BatchRows = 8192

  /** The runs merged at a time: each holds a batch and the compressed bytes of its row group */
  val MaxFanIn = 32

  private val MaxHeldBytes = 1L << 30

  private final class Part(val batch: ColumnBatch):
    val rows  = mutable.ArrayBuffer.empty[Int]
    var start = 0

end SortedRuns
