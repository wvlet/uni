package wvlet.uni.cloud.parquet.column

import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ColumnSelection
import wvlet.uni.cloud.parquet.ColumnVector
import wvlet.uni.cloud.parquet.ParquetDataset
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetField
import wvlet.uni.cloud.parquet.ParquetFilter

/** One step of a row filter: the fields it adds to the decoded ones, and the test of its rows */
private[parquet] final class FilterStep(
    val fields: IndexedSeq[ParquetField],
    val filter: ParquetFilter.RowFilter
)

/**
  * The rows to read of the row group whose first row is at `firstRow`, by position in the file:
  * those in `wanted` (None for all), without those a table deleted. Both are sorted.
  */
private[parquet] final class RowChoice(
    val deleted: Array[Long],
    val wanted: Option[Array[Long]],
    val firstRow: Long
):
  /** How many of the row group's `n` rows are wanted, deleted ones included */
  def countWanted(n: Long): Long =
    wanted match
      case None =>
        n
      case Some(w) =>
        (RowChoice.firstAtLeast(w, firstRow + n) - RowChoice.firstAtLeast(w, firstRow)).toLong

  /** The rows to read of the `n` rows from row `from` of the row group, or null for all of them */
  def select(from: Long, n: Int): Array[Int] =
    val start = firstRow + from
    wanted match
      case None =>
        ParquetDataset.liveRows(deleted, start, n)
      case Some(w) =>
        val lo   = RowChoice.firstAtLeast(w, start)
        val hi   = RowChoice.firstAtLeast(w, start + n)
        val rows = Array.tabulate(hi - lo)(i => (w(lo + i) - start).toInt)
        val live =
          if deleted.isEmpty then
            rows
          else
            rows.filter(r => java.util.Arrays.binarySearch(deleted, start + r) < 0)
        if live.length == n then
          null
        else
          live

end RowChoice

private[parquet] object RowChoice:
  /** The index of the first of the sorted, distinct positions that is at least `position` */
  def firstAtLeast(positions: Array[Long], position: Long): Int =
    val i = java.util.Arrays.binarySearch(positions, position)
    if i >= 0 then
      i
    else
      -i - 1

/**
  * The batches of one row group under a row filter or for chosen rows, decoded filter-first (late
  * materialization).
  *
  * Each batch decodes the `eager` fields for every row with [[ColumnChunkCursor]]s, as
  * [[RowGroupBatches]] does: the first step's fields, and those too large for a
  * [[SelectiveCursor]]. The steps then run in order, each decoding its fields for the rows still
  * selected, and dropping the rows its test rejects. A step tests the decoded columns in place,
  * through a selection vector, rather than gathering them for the rows that remain: each column is
  * gathered once, for the output. The `payload` fields are decoded last, for the rows that pass
  * every step; when none does, later fields read no values. When one batch holds the whole row
  * group and its selected rows are dense, a column has little to skip: `bulk` then gives the cursor
  * that decodes every row of it as an unfiltered read does, if the column fits in one batch. Rows
  * that `choice` leaves out are dropped before the first step. Batches come with the `output`
  * fields only, in their order, and may have no rows.
  */
private[parquet] final class FilteredBatches(
    output: IndexedSeq[ParquetField],
    eagerFields: IndexedSeq[ParquetField],
    eager: IndexedSeq[ColumnChunkCursor],
    steps: IndexedSeq[FilterStep],
    payload: IndexedSeq[ParquetField],
    selective: Map[Int, SelectiveCursor],
    bulk: Int => Option[ColumnChunkCursor],
    pageGap: Int => Int,
    numRows: Long,
    batchSize: Int,
    binaryAsString: Boolean,
    int32DecimalAsLong: Boolean,
    choice: RowChoice
) extends Iterator[ColumnBatch]:
  if numRows < 0 then
    throw ParquetException.corrupt(s"row group has ${numRows} rows")

  // Without columns, no data bounds the rows, as in RowGroupBatches
  if eager.isEmpty && selective.isEmpty && numRows > ValueBuffer.MaxArrayLength then
    throw ParquetException.unsupported(
      s"reading a row group of ${numRows} rows without columns. Select a column to read it"
    )

  private var remaining = numRows
  // A row group without rows still gives one (empty) batch
  private var first = true
  // The columns a bulk cursor has read to their end
  private val bulkRead = scala.collection.mutable.Set.empty[Int]

  def hasNext: Boolean = remaining > 0 || first

  def next(): ColumnBatch =
    if !hasNext then
      throw java.util.NoSuchElementException("no more batches in this row group")
    first = false
    val target = math.min(remaining, batchSize.toLong).toInt
    val rows   =
      if eager.isEmpty then
        target
      else
        eager.map(_.fill(target, toEnd = target == remaining)).min
    if rows == 0 && target > 0 then
      throw ParquetException.corrupt(
        s"a column ends ${remaining} rows before the row group's ${numRows} rows"
      )
    val columns = eager.map(c => c.field.columnIndex -> c.take(rows)).toMap
    val start   = numRows - remaining
    remaining -= rows
    // Each decoded column, with the level it was decoded at. A level's index map gives, for each
    // row still selected, the index of the row in the level's columns: null while they are equal,
    // which holds for the latest level and for every level until a step drops a row
    val decoded = scala.collection.mutable.LinkedHashMap.empty[String, (ColumnVector, Int)]
    val index   = scala.collection.mutable.ArrayBuffer.empty[Array[Int]]
    def addLevel(vs: IndexedSeq[ColumnVector], ix: Array[Int] = null): Unit =
      val level = index.size
      index += ix
      vs.foreach(v => decoded.getOrElseUpdate(v.name, (v, level)))
    addLevel(vectors(Assembly.build(eagerFields, columns, rows, int32DecimalAsLong)))
    columns.values.foreach(_.releaseLevels())

    // The rows still selected, as row numbers of the batch (null for all of them), and their count
    var selected: Array[Int] = null
    var n                    = rows
    val live                 = choice.select(start, rows)
    if live != null then
      selected = live
      index(0) = live
      n = live.length
    // Every row, until a step drops one
    lazy val all = Array.range(0, rows)
    def current  =
      if selected != null then
        selected
      else
        all
    // Decodes fields for the selected rows, or for every row when few of them are dropped
    def read(fields: IndexedSeq[ParquetField]): Unit =
      val inBulk =
        if rows == numRows then
          fields
            .filter { f =>
              val gap = FilteredBatches.leaves(f).map(p => pageGap(p.columnIndex)).min
              FilteredBatches.isDense(selected, n, rows, gap)
            }
            .flatMap(f => readBulk(f, rows).map(f -> _))
        else
          IndexedSeq.empty
      if inBulk.nonEmpty then
        addLevel(build(inBulk.map(_._1), inBulk.flatMap(_._2), rows), selected)
      val rest = fields.filterNot(f => inBulk.exists(_._1 eq f))
      if rest.nonEmpty then
        addLevel(decode(rest, rows, current, n))
    val column   = (name: String) => decoded(name)._1
    val position = (name: String) => index(decoded(name)._2)
    steps.foreach { step =>
      read(step.fields)
      if n > 0 then
        // Tests the selected rows in place, by their positions among them
        val kept = step.filter.select(column, position, Array.range(0, n), n)
        if kept.length < n then
          var l = 0
          while l < index.size do
            val ix = index(l)
            index(l) =
              if ix == null then
                kept
              else
                kept.map(ix(_))
            l += 1
          selected =
            if selected == null then
              kept
            else
              kept.map(selected(_))
          n = kept.length
    }
    read(payload)
    if remaining == 0 then
      eager.foreach(_.checkDone())
      selective.foreach { (i, c) =>
        if !bulkRead.contains(i) then
          c.checkDone()
      }
    // Each output column is gathered once, from the level it was decoded at
    ColumnBatch(
      n,
      output.map { f =>
        val (all, level) = decoded(f.name)
        val v            = ColumnSelection.prune(all, f)
        val ix           = index(level)
        if ix == null then
          v
        else
          ColumnVector.take(v, ix)
      }
    )

  end next

  /** Decodes the fields for the `n` selected rows of the next `rows` */
  private def decode(
      fields: IndexedSeq[ParquetField],
      rows: Int,
      selected: Array[Int],
      n: Int
  ): IndexedSeq[ColumnVector] =
    val leaves = fields.flatMap(FilteredBatches.leaves)
    build(fields, leaves.map(p => selective(p.columnIndex).select(rows, selected, n)), n)

  private def build(
      fields: IndexedSeq[ParquetField],
      data: IndexedSeq[ColumnData],
      n: Int
  ): IndexedSeq[ColumnVector] =
    val columns = data.map(d => d.field.columnIndex -> d).toMap
    val out     = vectors(Assembly.build(fields, columns, n, int32DecimalAsLong))
    data.foreach(_.releaseLevels())
    out

  /** The columns of a field for every row, or None to read them through their selective cursors */
  private def readBulk(field: ParquetField, rows: Int): Option[Seq[ColumnData]] =
    val cursors = FilteredBatches.leaves(field).flatMap(p => bulk(p.columnIndex))
    if cursors.size == FilteredBatches.leaves(field).size &&
      cursors.forall(_.fill(rows, toEnd = true) == rows)
    then
      val data = cursors.map(_.take(rows))
      cursors.foreach { c =>
        c.checkDone()
        bulkRead += c.field.columnIndex
      }
      Some(data)
    else
      None

  private def vectors(vs: IndexedSeq[ColumnVector]): IndexedSeq[ColumnVector] =
    if binaryAsString then
      vs.map(ColumnVector.withBinaryAsString)
    else
      vs

end FilteredBatches

private[parquet] object FilteredBatches:
  // Reading only the selected values costs more than reading all of them from about this share on:
  // 25% for short values, 35% for long strings
  private final val DensePercent = 35

  // A gap of this many rows may hold whole pages, which a selective read skips
  private[parquet] final val PageGap = 1024

  /**
    * Whether so many of the rows are selected (null: all of them), and so evenly spread, that a
    * selective read has little to skip. A gap of `gap` rows may hold whole pages.
    */
  private[parquet] def isDense(
      selected: Array[Int],
      n: Int,
      rows: Int,
      gap: Int = PageGap
  ): Boolean =
    if selected == null then
      true
    else if n.toLong * 100 < rows.toLong * DensePercent then
      false
    else
      rowsInGaps(selected, n, rows, gap) <= rows / 16

  /**
    * How many of the rows are in gaps between selected rows long enough to hold whole pages: `gap`
    * rows or more
    */
  private[parquet] def rowsInGaps(
      selected: Array[Int],
      n: Int,
      rows: Int,
      gap: Int = PageGap
  ): Int =
    var skippable = 0
    var next      = 0
    var i         = 0
    while i <= n do
      val r =
        if i < n then
          selected(i)
        else
          rows
      if r - next >= gap then
        skippable += r - next
      next = r + 1
      i += 1
    skippable

  def leaves(f: ParquetField): Seq[ParquetField.Primitive] =
    f match
      case p: ParquetField.Primitive =>
        Seq(p)
      case g: ParquetField.Group =>
        g.children.flatMap(leaves)

end FilteredBatches
