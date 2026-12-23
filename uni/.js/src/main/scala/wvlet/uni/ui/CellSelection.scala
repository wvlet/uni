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
  private[ui] lazy val rowSet: Set[K] = rows.toSet

  def contains(c: CellKey[K]): Boolean = rowSet.contains(c.row) && columns.contains(c.column)

object CellRange:
  /** The range of one cell. */
  def cell[K](c: CellKey[K]): CellRange[K] = CellRange(c, c, Seq(c.row), Seq(c.column))

  /**
    * The rectangle between two cells; None when the table doesn't show one of them. `rowsBetween`
    * gives the shown rows from one to another, in either direction.
    */
  private[ui] def between[K](
      anchor: CellKey[K],
      focus: CellKey[K],
      rowsBetween: (K, K) => Option[Seq[K]],
      columns: Seq[String]
  ): Option[CellRange[K]] =
    val i = columns.indexOf(anchor.column)
    val j = columns.indexOf(focus.column)
    if i < 0 || j < 0 then
      None
    else
      rowsBetween(anchor.row, focus.row).map(
        CellRange(anchor, focus, _, columns.slice(math.min(i, j), math.max(i, j) + 1))
      )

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
  override def rows: Set[K]                           = variable.get.fold(Set.empty)(_.rowSet)

  override def select(c: CellKey[K], cause: ChangeCause, handler: ChangeHandler): Boolean = write(
    Some(CellRange.cell(c)),
    cause,
    handler
  )

  // Where the last extension that onChange refused went, so that the next one keeps the anchor
  private var refused: Option[CellKey[K]] = None

  /**
    * Extend the range to `to`. It keeps its anchor while `active`, the cell the user is on, is its
    * moving corner, or no cell is active; after a move without Shift, a new range starts at
    * `active`.
    */
  def extendTo(
      to: CellKey[K],
      active: Option[CellKey[K]],
      rowsBetween: (K, K) => Option[Seq[K]],
      columns: Seq[String],
      cause: ChangeCause,
      handler: ChangeHandler
  ): Boolean =
    val anchor = variable
      .get
      .filter(r => active.forall(a => a == r.focus || refused.contains(a)))
      .map(_.anchor)
    // An anchor that a filter hides gives way to the active cell
    val next = (anchor.toSeq ++ active)
      .iterator
      .flatMap(CellRange.between(_, to, rowsBetween, columns))
      .nextOption()
    val accepted = write(next.orElse(Some(CellRange.cell(to))), cause, handler)
    refused = Option.when(!accepted)(to)
    accepted

  def write(r: Option[CellRange[K]], cause: ChangeCause, handler: ChangeHandler): Boolean =
    ChangeGate.write(variable, "selectedCells", r, cause, handler)

end CellRanges
