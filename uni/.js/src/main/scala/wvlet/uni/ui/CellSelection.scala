/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.ui

import wvlet.uni.rx.{Rx, RxVar}

/** One cell of a [[DataTable]]: the key of its row and the id of its column. */
case class CellKey[K](row: K, column: String)

/**
  * The rectangle of cells selected in a [[DataTable]] with [[DataTable.withSelectedCells]].
  *
  * @param anchor
  *   the cell the selection started from, which stays while Shift extends it
  * @param focus
  *   the opposite corner, which Shift with an arrow key or a click moves
  * @param rows
  *   the keys of the rows, in the order the table showed them
  * @param columns
  *   the ids of the columns, from the first to the last
  */
case class CellRange[K](anchor: CellKey[K], focus: CellKey[K], rows: Seq[K], columns: Seq[String]):
  private lazy val rowSet: Set[K] = rows.toSet

  def contains(c: CellKey[K]): Boolean = rowSet.contains(c.row) && columns.contains(c.column)

object CellRange:
  /** The range of one cell. */
  def cell[K](c: CellKey[K]): CellRange[K] = CellRange(c, c, Seq(c.row), Seq(c.column))

  /**
    * The rectangle between two cells of a table showing `rows` and `columns`; None when the table
    * doesn't show one of them.
    */
  def between[K](
      anchor: CellKey[K],
      focus: CellKey[K],
      rows: Seq[K],
      columns: Seq[String]
  ): Option[CellRange[K]] =
    def span[X](xs: Seq[X], a: X, b: X): Option[Seq[X]] =
      val i = xs.indexOf(a)
      val j = xs.indexOf(b)
      Option.when(i >= 0 && j >= 0)(xs.slice(math.min(i, j), math.max(i, j) + 1))
    for
      r <- span(rows, anchor.row, focus.row)
      c <- span(columns, anchor.column, focus.column)
    yield CellRange(anchor, focus, r, c)

end CellRange

/** The app's variable for the cells a grid selects: one cell, or a rectangle. */
private[ui] trait CellSelection[K]:
  def variable: RxVar[?]

  /** True when the user can select more than one cell. */
  def multiple: Boolean
  def isSelected(c: CellKey[K]): Rx[Boolean]

  /** The selected cell, or the corner of the range that moves. */
  def focus: Option[CellKey[K]]
  def rows: Set[K]

  /** Select only `c`. */
  def select(c: CellKey[K], cause: ChangeCause, handler: ChangeHandler): Boolean

private[ui] class OneCell[K](val variable: RxVar[Option[CellKey[K]]]) extends CellSelection[K]:
  override def multiple: Boolean                      = false
  override def isSelected(c: CellKey[K]): Rx[Boolean] = variable.map(_.contains(c))
  override def focus: Option[CellKey[K]]              = variable.get
  override def rows: Set[K]                           = variable.get.map(_.row).toSet

  override def select(c: CellKey[K], cause: ChangeCause, handler: ChangeHandler): Boolean =
    ChangeGate.write(variable, "selectedCell", Some(c), cause, handler)

private[ui] class CellRanges[K](val variable: RxVar[Option[CellRange[K]]]) extends CellSelection[K]:
  override def multiple: Boolean                      = true
  override def isSelected(c: CellKey[K]): Rx[Boolean] = variable.map(_.exists(_.contains(c)))
  override def focus: Option[CellKey[K]]              = variable.get.map(_.focus)
  override def rows: Set[K]                           = variable.get.fold(Set.empty)(_.rows.toSet)

  override def select(c: CellKey[K], cause: ChangeCause, handler: ChangeHandler): Boolean = write(
    Some(CellRange.cell(c)),
    cause,
    handler
  )

  /**
    * Extend the range to `to`. It keeps its anchor while `active`, the cell the user is on, is its
    * moving corner; after a move without Shift, a new range starts at `active`.
    */
  def extendTo(
      to: CellKey[K],
      active: CellKey[K],
      rows: Seq[K],
      columns: Seq[String],
      cause: ChangeCause,
      handler: ChangeHandler
  ): Boolean =
    val anchor = variable.get.filter(_.focus == active).fold(active)(_.anchor)
    write(
      CellRange.between(anchor, to, rows, columns).orElse(Some(CellRange.cell(to))),
      cause,
      handler
    )

  def write(r: Option[CellRange[K]], cause: ChangeCause, handler: ChangeHandler): Boolean =
    ChangeGate.write(variable, "selectedCells", r, cause, handler)

end CellRanges
