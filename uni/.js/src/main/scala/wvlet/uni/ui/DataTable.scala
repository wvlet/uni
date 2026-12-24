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

import org.scalajs.dom
import wvlet.uni.dom.{AnyRealm, Focus, OnMount}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.agent.AgentAction
import wvlet.uni.ui.base.{Ids, Reorder, TextDirection, Windowing}

import scala.language.implicitConversions
import scala.scalajs.js

enum SortDirection:
  case Ascending,
    Descending

/** Which column a [[DataTable]] is sorted by, and in which direction. */
case class SortBy(column: String, direction: SortDirection = SortDirection.Ascending)

/**
  * One column of a [[DataTable]]: an id (used by [[SortBy]]), a header, and how to render a cell.
  *
  * {{{
  *   Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method)
  *   Column[Call]("millis", "Time", cell = c => f"\${c.millis}%.1f ms").sortBy(_.millis).withWidth("96px").alignEnd
  *   Column[Row]("total", "total", cell = r => span(r.total)).withSubtitle("bigint").alignEnd
  * }}}
  *
  * @param width
  *   a CSS grid track size, such as `"120px"`, `"2fr"`, or `"minmax(80px, 1fr)"`; by default the
  *   columns share the width equally
  */
class Column[A] private (
    val id: String,
    val header: String,
    val cell: A => DomNode,
    val ordering: Option[Ordering[A]],
    val width: String,
    val end: Boolean,
    val subtitle: Option[String]
):
  private def copy(
      ordering: Option[Ordering[A]] = ordering,
      width: String = width,
      end: Boolean = end,
      subtitle: Option[String] = subtitle
  ): Column[A] = new Column(id, header, cell, ordering, width, end, subtitle)

  /** Let the user sort by this column, comparing rows by `f`. */
  def sortBy[B](f: A => B)(using o: Ordering[B]): Column[A] = copy(ordering = Some(o.on(f)))

  /** Let the user sort by this column with `o`. */
  def withOrdering(o: Ordering[A]): Column[A] = copy(ordering = Some(o))
  def noOrdering(): Column[A]                 = copy(ordering = None)

  def withWidth(w: String): Column[A] = copy(width = w)

  /** Align the header and cells to the end, as for numbers. */
  def alignEnd: Column[A] = copy(end = true)

  /**
    * A second, smaller line under the header, such as the column's type in a grid of query results.
    * It describes the column header (`aria-describedby`) but is not part of its name, which stays
    * `header`.
    */
  def withSubtitle(s: String): Column[A] = copy(subtitle = Some(s))
  def noSubtitle(): Column[A]            = copy(subtitle = None)

end Column

object Column:
  /** The width of a column without [[Column.withWidth]]: an equal share. */
  private[ui] val shared = "minmax(0, 1fr)"

  // `new` is required in this file: the `apply` below replaces the constructor proxy
  def apply[A](id: String, header: String, cell: A => DomNode): Column[A] =
    new Column(
      id,
      header,
      cell,
      ordering = None,
      width = Column.shared,
      end = false,
      subtitle = None
    )

/**
  * A table of rows with a sticky header, sortable columns, and row selection. Only the rows in view
  * are rendered, as in [[VirtualList]], so every row is `rowHeight` pixels (32 by default) and the
  * table scrolls inside its own box.
  *
  * {{{
  *   val sort = Rx.variable(Option(SortBy("millis", SortDirection.Descending)))
  *   DataTable(log.calls, key = _.id, columns = Seq(
  *     Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method),
  *     Column[Call]("millis", "Time", cell = c => f"\${c.millis}%.1f ms").sortBy(_.millis).alignEnd
  *   )).withLabel("RPC calls").withSort(sort).onSelect(c => show(c))
  * }}}
  *
  * A click on a sortable header cycles ascending, descending, and unsorted. The table is one tab
  * stop that moves by cell, as in the WAI-ARIA grid pattern: Up, Down, PageUp, and PageDown move
  * the highlighted row and keep the column; Left and Right move along the row; Home and End go to
  * the row's first and last cell, Ctrl (or ⌘) with Home to the header's first cell, and with End to
  * the last cell of the last row. With [[withMultiSelect]], Shift with Home or End extends the
  * selection to the first or last row. `aria-activedescendant` names the active cell, which has
  * `data-active="true"`. Enter or a click selects the row, and a click also makes its cell active.
  *
  * The header row is part of the grid: Up from the first row moves to it and Down back, and Enter
  * or Space on a sortable header sorts as a click does, so sort buttons are not tab stops of their
  * own. Enter or F2 on a cell that holds a widget (a button, a link, a field) moves the focus into
  * it, Tab and Shift+Tab then cycle through that cell's widgets, and Escape or F2 brings the focus
  * back to the cell; widgets in cells leave the tab order. With [[withSelectedCell]], Enter, Space,
  * or a click selects the active cell instead of the row. The container is `div.uni-list.uni-table`
  * with `role="grid"`; the header row is `div.uni-table__header`, and each row is a
  * `div.uni-list__row` of `div.uni-table__cell`s, laid out by the CSS grid in
  * `--uni-table-columns`.
  *
  * For a query result, [[withPreviewRows]] shows the first rows with a "+1,234 more rows" footer,
  * and [[withAutoHeight]] makes the box as tall as its rows, so a short result ends at its last
  * row:
  *
  * {{{
  *   DataTable(result.rows, key = _.index, columns = cols)
  *     .noSelection().withPreviewRows(10).withAutoHeight(maxRows = 30)
  * }}}
  */
class DataTable[A, K] private (
    rows: Rx[Seq[A]],
    key: A => K,
    columns: Seq[Column[A]],
    label: Option[String],
    sort: RxVar[Option[SortBy]],
    selected: RxVar[Option[K]],
    onSelectFn: A => Unit,
    rowHeight: Int,
    changeHandler: ChangeHandler,
    multiSelected: Option[RxVar[Set[K]]],
    reorderable: Option[RxVar[Seq[A]]],
    rowLabel: Option[A => String],
    agentConfirm: Option[A => Option[String]],
    cells: Option[CellSelection[K]],
    selectable: Boolean,
    centerHeaders: Boolean,
    previewRows: Option[Int],
    autoHeightRows: Option[Int],
    rowHeights: Option[A => Int],
    gridStyle: Boolean,
    measureRows: Boolean
) extends RxElement:

  private def copy(
      label: Option[String] = label,
      sort: RxVar[Option[SortBy]] = sort,
      selected: RxVar[Option[K]] = selected,
      onSelectFn: A => Unit = onSelectFn,
      rowHeight: Int = rowHeight,
      changeHandler: ChangeHandler = changeHandler,
      multiSelected: Option[RxVar[Set[K]]] = multiSelected,
      reorderable: Option[RxVar[Seq[A]]] = reorderable,
      rowLabel: Option[A => String] = rowLabel,
      agentConfirm: Option[A => Option[String]] = agentConfirm,
      cells: Option[CellSelection[K]] = cells,
      selectable: Boolean = selectable,
      centerHeaders: Boolean = centerHeaders,
      previewRows: Option[Int] = previewRows,
      autoHeightRows: Option[Int] = autoHeightRows,
      rowHeights: Option[A => Int] = rowHeights,
      gridStyle: Boolean = gridStyle,
      measureRows: Boolean = measureRows
  ): DataTable[A, K] =
    new DataTable(
      rows,
      key,
      columns,
      label,
      sort,
      selected,
      onSelectFn,
      rowHeight,
      changeHandler,
      multiSelected,
      reorderable,
      rowLabel,
      agentConfirm,
      cells,
      selectable,
      centerHeaders,
      previewRows,
      autoHeightRows,
      rowHeights,
      gridStyle,
      measureRows
    )

  /** The accessible name of the table. */
  def withLabel(l: String): DataTable[A, K] = copy(label = Some(l))
  def noLabel(): DataTable[A, K]            = copy(label = None)

  /** The sort state, set by header clicks; the app can also set or save it. */
  def withSort(s: RxVar[Option[SortBy]]): DataTable[A, K] = copy(sort = s)

  /** The key of the selected row, set by Enter or a click. */
  def withSelected(s: RxVar[Option[K]]): DataTable[A, K] = copy(selected = s)

  /**
    * Lets the user select several rows, whose keys live in `s`: Shift or Ctrl (⌘) with a click,
    * Shift with Up, Down, Home, End, PageUp, or PageDown, Space, Ctrl+A, and Escape change the set,
    * as in a file list. The table then leaves [[withSelected]]'s variable alone.
    */
  def withMultiSelect(s: RxVar[Set[K]]): DataTable[A, K] = copy(multiSelected = Some(s))

  /** Selects one row at a time, in [[withSelected]]'s variable (the default). */
  def noMultiSelect(): DataTable[A, K] = copy(multiSelected = None)

  /**
    * Lets the user select one cell, whose row key and column id live in `s`: Enter, Space, or a
    * click selects the active cell, which then has `aria-selected="true"`, and [[onSelect]] runs
    * with its row. While set, rows are not selected: the table leaves [[withSelected]]'s and
    * [[withMultiSelect]]'s variables alone and its multiple-selection keys are off.
    */
  def withSelectedCell(s: RxVar[Option[CellKey[K]]]): DataTable[A, K] = copy(cells =
    Some(OneCell(s))
  )

  /** Selects rows again, as [[withSelected]] or [[withMultiSelect]] set them (the default). */
  def noSelectedCell(): DataTable[A, K] = copy(cells = None)

  /**
    * Lets the user select a rectangle of cells, as in a spreadsheet: a click, Enter, or Space
    * selects one cell as [[withSelectedCell]] does, and Shift with a click, an arrow key, Home,
    * End, PageUp, or PageDown extends it from there (Ctrl or ⌘ with Shift+Home or Shift+End to the
    * first or last cell). Ctrl+A selects every cell, and Escape clears. Each selected cell has
    * `aria-selected="true"`. It replaces [[withSelectedCell]], and rows are not selected.
    *
    * The range keeps its cells when the table is sorted again.
    */
  def withSelectedCells(s: RxVar[Option[CellRange[K]]]): DataTable[A, K] = copy(cells =
    Some(CellRanges(s))
  )

  /** Selects rows again (the default). */
  def noSelectedCells(): DataTable[A, K] = copy(cells = None)

  /**
    * Selects nothing, as in a read-only grid of query results: a click, Enter, or Space leaves no
    * row or cell selected (no `aria-selected`, no selected background) and only runs [[onSelect]].
    * Hover, the active cell, the keys, and sorting work as before. It overrides [[withSelected]],
    * [[withMultiSelect]], and [[withSelectedCell]], whose variables the table then leaves alone.
    */
  def noSelection(): DataTable[A, K] = copy(selectable = false)

  /** Selects rows or a cell, as the other options set (the default). */
  def withSelection(): DataTable[A, K] = copy(selectable = true)

  /**
    * Centers each header over its column, as in a grid of query results; cells keep their own
    * alignment.
    */
  def withCenteredHeaders(): DataTable[A, K] = copy(centerHeaders = true)

  /** Aligns each header as its column's cells (the default). */
  def noCenteredHeaders(): DataTable[A, K] = copy(centerHeaders = false)

  /**
    * Draws the table as a grid of query results: lines between the cells, a shaded header, and
    * columns as wide as their content (up to 400px) instead of sharing the table's width. A column
    * with [[Column.withWidth]] keeps that width. The content of the header and of the rows shown so
    * far counts, so a column can grow while the user scrolls; other `rows` start over. The table is
    * as wide as its columns, or as its [[withPreviewRows]] footer when that is wider. Past its
    * container it scrolls, or a [[ScrollArea]] around it.
    */
  def withGridStyle(): DataTable[A, K] = copy(gridStyle = true)

  /** Lines between the rows only, and columns that share the width (the default). */
  def noGridStyle(): DataTable[A, K] = copy(gridStyle = false)

  /**
    * Shows only the first `n` rows, after sorting all of them, as a preview of a query result. When
    * there are more, a footer row below them reads "+1,234 more rows"; Enter, Space, or a click on
    * it shows every row, and then "Show fewer rows" folds them back. New `rows` start folded again.
    * The footer is the grid's last row: Down from the last shown row moves onto it, and Enter on it
    * moves on to the first row it shows.
    */
  def withPreviewRows(n: Int): DataTable[A, K] =
    require(n >= 1, s"withPreviewRows needs at least one row: ${n}")
    copy(previewRows = Some(n))

  /** Shows every row (the default). */
  def noPreviewRows(): DataTable[A, K] = copy(previewRows = None)

  /**
    * Makes the table as tall as its header, its rows up to `maxRows`, the [[withPreviewRows]]
    * footer, and its horizontal scrollbar, so a short table has no empty space below its last row
    * and a longer one scrolls. A `height` in the app's own style still wins, and a `max-height`
    * limits it.
    */
  def withAutoHeight(maxRows: Int): DataTable[A, K] =
    require(maxRows >= 1, s"withAutoHeight needs at least one row: ${maxRows}")
    copy(autoHeightRows = Some(maxRows))

  /** Leaves the height to the app's style (the default). */
  def noAutoHeight(): DataTable[A, K] = copy(autoHeightRows = None)

  /**
    * Lets the user reorder the rows by dragging one, or with Alt+ArrowUp, Alt+ArrowDown, Alt+Home,
    * and Alt+End on the active row, as [[base.Reorder]] does. The new order is written to `order`,
    * the variable the table shows, after [[onChange]] sees it under the key `order`. With
    * [[withMultiSelect]], a selected row moves the whole selection as one block. While a column
    * sort is applied, the rows keep the sorted order and can't be moved.
    */
  def withReorder(order: RxVar[Seq[A]]): DataTable[A, K] = copy(reorderable = Some(order))
  def noReorder(): DataTable[A, K]                       = copy(reorderable = None)

  /**
    * Runs when Enter or a click selects a row, or with [[withSelectedCell]] a cell in it;
    * [[ChangeCause.current]] tells which.
    */
  def onSelect(f: A => Unit): DataTable[A, K] = copy(onSelectFn = f)

  /**
    * Called before the selection, the sort, or the order changes; `cancel()` keeps the current
    * state. Keys: `selected` (rows), `selectedCell`, `selectedCells`, `sort`, and `order`.
    */
  def onChange(f: ChangeHandler): DataTable[A, K] = copy(changeHandler = f)

  /**
    * The text that names a row for [[wvlet.uni.ui.agent.UiAgent]] (its snapshot items, its `select`
    * action, and its change feed) and in reorder announcements. Without it, a row is named by its
    * key's `toString`. Labels are computed once per `rows` value, so `f` should depend only on the
    * row.
    */
  def withRowLabel(f: A => String): DataTable[A, K] = copy(rowLabel = Some(f))
  def noRowLabel(): DataTable[A, K]                 = copy(rowLabel = None)

  /**
    * Rows an agent may select or drop from the selection only after the human allows it: `f` gives
    * the question for a guarded row, or None. It works for rows scrolled out of view too, since it
    * reads the data rather than the rendered row.
    *
    * {{{
    *   .withAgentConfirm(u => Option.when(u.role == "admin")(s"Change the selection of \${u.name}?"))
    * }}}
    */
  def withAgentConfirm(f: A => Option[String]): DataTable[A, K] = copy(agentConfirm = Some(f))
  def noAgentConfirm(): DataTable[A, K]                         = copy(agentConfirm = None)

  /** The height of every row in pixels (32 by default). */
  def withRowHeight(h: Int): DataTable[A, K] = copy(rowHeight = h)

  /**
    * The height of each row in pixels, for rows of different heights, such as a cell that may hold
    * several lines of text. The table computes `f` for every row when its rows change, so `f`
    * should be quick and depend only on the row. Without it, every row has the same height.
    *
    * {{{
    *   .withRowHeights(line => 8 + 16 * line.text.linesIterator.size)
    * }}}
    */
  def withRowHeights(f: A => Int): DataTable[A, K] = copy(rowHeights = Some(f))
  def noRowHeights(): DataTable[A, K]              = copy(rowHeights = None)

  /**
    * Makes each row as tall as its content, so that long text wraps, and at least [[withRowHeight]]
    * pixels. Only rows near the view are measured. The others count with [[withRowHeight]], or with
    * [[withRowHeights]] when it is set, until the user scrolls to them, so the scrollbar can shift
    * a little; the rows in view stay in place. A row follows later changes of its height, such as
    * an edit or a new width.
    *
    * {{{
    *   .withMeasuredRowHeights()
    * }}}
    */
  def withMeasuredRowHeights(): DataTable[A, K] = copy(measureRows = true)

  /** Gives rows the height that [[withRowHeight]] or [[withRowHeights]] sets (the default). */
  def noMeasuredRowHeights(): DataTable[A, K] = copy(measureRows = false)

  // The active column; the row comes from the list's active row, or the header while `onHeader`
  private val activeColumn = Rx.variable(0)
  private val onHeader     = Rx.variable(false)
  // The "+N more rows" footer is active instead of a row
  private val onFooter                     = Rx.variable(false)
  private val tableId                      = Ids.next("uni-table")
  private def headerCellId(i: Int): String = s"${tableId}-header-${i}"
  private val footerCellId                 = s"${tableId}-footer"

  // The rows the user expanded past the preview, until other rows come; a change bumps `toggled`
  private var expandedRows: Option[Seq[A]] = None
  private val toggled                      = Rx.variable(0)

  // How the preview stands for the current rows, for the footer and the agent's actions. Set
  // where `shown` reads the rows: a mapped Rx runs its map once per subscriber, and the footer has
  // several, so deriving it from `rows` again would rebuild a mapped result for each.
  private val preview = Rx.variable(DataTable.Preview[A](Seq.empty, previewRows, expanded = false))

  private def toggleRows(p: DataTable.Preview[A]): Unit =
    expandedRows =
      if p.expanded then
        None
      else
        Some(p.rows)
    toggled.update(_ + 1)

  // The list, set when the table renders, for the key and focus handlers
  private var list: Option[ListCore[A, K]] = None
  // A widget in a body cell that has the focus, to bring the focus back if its row unmounts
  private var widget: Option[dom.Element] = None

  private def plain(e: dom.KeyboardEvent): Boolean = !(e.altKey || e.ctrlKey || e.metaKey)

  // Keys the table handles before the list's own: the header row, and moving into and out of
  // widgets in cells
  private def firstKey(e: dom.KeyboardEvent): Boolean = list.exists { core =>
    if e.target ne e.currentTarget then
      widgetKey(core, e)
    else if rangeKey(core, e) then
      true
    else if onFooter.get then
      footerKey(core, e)
    else if onHeader.get then
      headerKey(core, e)
    else
      bodyKey(core, e)
  }

  private def ranges: Option[CellRanges[K]] = cells
    .filter(_ => selectable)
    .collect { case r: CellRanges[K @unchecked] =>
      r
    }

  private def activeCell(core: ListCore[A, K]): Option[CellKey[K]] =
    for
      k <- core.activeNow
      c <- columns.lift(activeColumn.get)
    yield CellKey(k, c.id)

  // Extend the range to `to` from the active cell, or from the range's anchor
  private def extendRange(core: ListCore[A, K], to: CellKey[K], cause: ChangeCause): Unit = ranges
    .foreach(
      _.extendTo(to, activeCell(core), core.rowsBetween, columns.map(_.id), cause, changeHandler)
    )

  // The keys of withSelectedCells: Shift with a move extends the range, Ctrl+A, and Escape
  private def rangeKey(core: ListCore[A, K], e: dom.KeyboardEvent): Boolean = ranges.exists { r =>
    val toRow = e.ctrlKey || e.metaKey
    val row   = core.activeRowIndex
    val col   = activeColumn.get
    if e.altKey then
      false
    else if !e.shiftKey then
      if toRow && e.key.toLowerCase == "a" then
        val all =
          for
            top    <- core.rows.headOption
            bottom <- core.rows.lastOption
            first  <- columns.headOption
            last   <- columns.lastOption
          yield CellRange(
            CellKey(key(top), first.id),
            CellKey(key(bottom), last.id),
            core.order,
            columns.map(_.id)
          )
        all.foreach(x =>
          r.write(Some(x), ChangeCause.of(ChangeReason.NavigationKey, e), changeHandler)
        )
        true
      else
        // An Escape that onChange cancels can still close an enclosing dialog
        e.key == "Escape" && !toRow && r.variable.get.nonEmpty &&
        r.write(None, ChangeCause.of(ChangeReason.EscapeKey, e), changeHandler)
    else if row < 0 then
      false
    else
      val rowEnd    = e.key == "Home" || e.key == "End"
      val newColumn =
        if toRow && !rowEnd then
          None
        else
          DataTable.nextColumn(e.key, col, columns.size, TextDirection.mirrors(e))
      val newRow =
        if rowEnd && !toRow then
          None
        else
          core.nextIndex(e.key, row)
      if newColumn.isEmpty && newRow.isEmpty then
        false
      else
        val (toR, toC) = (newRow.getOrElse(row), newColumn.getOrElse(col))
        for
          a <- core.rows.lift(toR)
          c <- columns.lift(toC)
        do
          extendRange(core, CellKey(key(a), c.id), ChangeCause.of(ChangeReason.NavigationKey, e))
          core.moveTo(toR)
          moveColumn(core, toC)
        true
    end if
  }

  private def headerKey(core: ListCore[A, K], e: dom.KeyboardEvent): Boolean =
    val toRow = e.ctrlKey || e.metaKey
    e.key match
      case "ArrowDown" | "PageDown" if plain(e) =>
        leaveHeader(core, 0)
        true
      case "ArrowUp" | "PageUp" if plain(e) =>
        true
      case "End" if toRow && !e.altKey =>
        moveColumn(core, columns.size - 1)
        leaveHeader(core, core.rows.size - 1)
        true
      case "Home" if toRow && !e.altKey =>
        moveColumn(core, 0)
        true
      case "Enter" | " " if plain(e) && !e.shiftKey =>
        columns
          .lift(activeColumn.get)
          .filter(_.ordering.isDefined)
          .foreach(c => writeSort(c, ChangeCause.of(ChangeReason.Press, e)))
        true
      case _ if plain(e) && !e.shiftKey =>
        DataTable.nextColumn(e.key, activeColumn.get, columns.size, TextDirection.mirrors(e)) match
          case Some(c) =>
            moveColumn(core, c)
            true
          case None =>
            false
      // Other moves (Ctrl+Down, Shift+End) would move or extend rows behind the header
      case "ArrowDown" | "ArrowUp" | "ArrowLeft" | "ArrowRight" | "Home" | "End" | "PageUp" |
          "PageDown" =>
        true
      case _ =>
        false
    end match

  end headerKey

  // The footer is one cell: Up returns to the last row, and Enter or Space shows more or fewer
  // rows. Showing more moves to the first new row, the row the footer stood under, rather than
  // leaving the footer below the last of thousands of rows.
  private def footerKey(core: ListCore[A, K], e: dom.KeyboardEvent): Boolean =
    val toRow = e.ctrlKey || e.metaKey
    e.key match
      case "ArrowUp" | "PageUp" if plain(e) && !e.shiftKey =>
        leaveFooter(core, core.rows.size - 1)
        true
      case "Home" if toRow && !e.altKey && !e.shiftKey =>
        core.container.foreach(_.scrollTop = 0)
        enterHeader(core, 0)
        true
      case "Enter" | " " if plain(e) && !e.shiftKey =>
        Some(preview.get)
          .filter(_.hasFooter)
          .foreach { p =>
            toggleRows(p)
            if !p.expanded then
              leaveFooter(core, p.shown)
          }
        true
      case "ArrowDown" | "ArrowUp" | "ArrowLeft" | "ArrowRight" | "Home" | "End" | "PageUp" |
          "PageDown" =>
        true
      case _ =>
        false

  private def enterFooter(core: ListCore[A, K]): Unit =
    core.setActive(None)
    onHeader := false
    onFooter := true

  private def leaveFooter(core: ListCore[A, K], row: Int): Unit =
    onFooter := false
    if row >= 0 && row < core.rows.size then
      core.moveTo(row)
    else
      enterHeader(core, activeColumn.get)

  private def bodyKey(core: ListCore[A, K], e: dom.KeyboardEvent): Boolean =
    e.key match
      case "ArrowDown"
          if plain(e) && !e.shiftKey && core.activeRowIndex == core.rows.size - 1 &&
            preview.get.hasFooter =>
        enterFooter(core)
        true
      case "ArrowUp" if plain(e) && !e.shiftKey && core.activeRowIndex == 0 =>
        enterHeader(core, activeColumn.get)
        true
      // Ctrl+Shift+Home extends a multiple selection over rows, as the list does
      case "Home" if (e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey =>
        core.container.foreach(_.scrollTop = 0)
        enterHeader(core, 0)
        true
      case "Enter" | "F2" if plain(e) && !e.shiftKey =>
        activeCellWidgets(core).headOption match
          case Some(w) =>
            // The user may have scrolled away from the active cell
            core.container.foreach(revealColumn(_, activeColumn.get))
            DataTable.focusInPlace(w)
            true
          case None =>
            // Enter without a widget selects, as the list does; F2 has nothing to edit
            e.key == "F2"
      case _ =>
        false

  // Keys from a widget inside a body cell: Escape or F2 returns to the grid, and Tab cycles
  // through the cell's widgets
  private def widgetKey(core: ListCore[A, K], e: dom.KeyboardEvent): Boolean =
    val cell =
      e.target match
        case AnyRealm.Element(t) =>
          Option(t.closest(".uni-table__cell")).filter(c => core.container.exists(_.contains(c)))
        case _ =>
          None
    cell.filter(_.closest(".uni-list__spacer") != null) match
      case None =>
        false
      case Some(c) =>
        e.key match
          case "Escape" | "F2" if plain(e) && !e.shiftKey =>
            core.container.foreach(_.focus())
            true
          case "Tab" if plain(e) && DataTable.widgetsIn(c).nonEmpty =>
            val ws = DataTable.widgetsIn(c)
            val i  = ws.indexWhere(_ eq e.target)
            val n  =
              if e.shiftKey then
                (i - 1 + ws.size) % ws.size
              else
                (i + 1) % ws.size
            ws.lift(n).foreach(DataTable.focusInPlace)
            true
          case _ =>
            false

  private def activeCellWidgets(core: ListCore[A, K]): Seq[dom.HTMLElement] =
    for
      root <- core.container.toSeq
      k    <- core.activeNow.toSeq
      cell <-
        Option(AnyRealm.documentOf(root).getElementById(core.cellId(k, activeColumn.get))).toSeq
      if root.contains(cell)
      w <- DataTable.widgetsIn(cell)
    yield w

  private def moveColumn(core: ListCore[A, K], c: Int): Unit =
    if c != activeColumn.get then
      activeColumn := c
    core.container.foreach(revealColumn(_, c))

  private def enterHeader(core: ListCore[A, K], c: Int): Unit =
    core.setActive(None)
    onFooter := false
    onHeader := true
    moveColumn(core, c)

  private def leaveHeader(core: ListCore[A, K], row: Int): Unit =
    if row >= 0 && row < core.rows.size then
      onHeader := false
      core.moveTo(row)

  // Focus starts at the selected cell; a table without rows starts on its header
  private def beforeFocus(): Unit = list.foreach { core =>
    if !onHeader.get && !onFooter.get && core.activeNow.isEmpty then
      if core.rows.isEmpty then
        onHeader := true
      else
        cells
          .filter(_ => selectable)
          .flatMap(_.focus)
          .foreach { c =>
            val col = columns.indexWhere(_.id == c.column)
            if col >= 0 && core.indexOf(c.row).nonEmpty then
              activeColumn := col
              core.setActive(Some(c.row))
          }
  }

  // With withGridStyle, the widths of the columns' content so far; empty for new rows
  private var contentWidths: Seq[Int] = Nil

  // Set each column without a width of its own to the widest content in the header and the `added`
  // rows, or in every rendered row to start over. It runs before the browser paints the rows, so no
  // other widths show.
  private def fitColumns(el: dom.HTMLElement, added: Seq[dom.Element]): Unit =
    // Null while the table is still rendering, and without a box while it is hidden
    val header = el.querySelector(":scope > .uni-table__header > .uni-table__header-row")
    if gridStyle && header != null && header.getClientRects().length > 0 &&
      (added.nonEmpty || contentWidths.isEmpty)
    then
      val rowsToMeasure =
        if contentWidths.isEmpty then
          el.querySelectorAll(":scope > .uni-list__spacer > .uni-list__row").toSeq
        else
          added
      val setColumns =
        (widths: Seq[String]) => el.style.setProperty("--uni-table-columns", widths.mkString(" "))
      val scrollers = (
        Seq(el) ++
          Option(el.closest(".uni-scroll-area__view")).collect { case AnyRealm.HTMLElement(v) =>
            v
          }
      ).map(s => (s, s.scrollLeft))
      setColumns(columns.map(_ => "max-content"))
      val measured = (header +: rowsToMeasure).map(
        _.children
          .toSeq
          .collect { case AnyRealm.HTMLElement(c) =>
            c.offsetWidth.toInt
          }
      )
      contentWidths = columns
        .indices
        .map { i =>
          val widest = measured.iterator.flatMap(_.lift(i)).maxOption.getOrElse(0)
          // One more pixel, since offsetWidth rounds
          math.max(
            contentWidths.lift(i).getOrElse(0),
            math.min(widest + 1, DataTable.maxContentWidth)
          )
        }
      setColumns(
        columns
          .zip(contentWidths)
          .map { (c, w) =>
            if c.width == Column.shared then
              s"${w}px"
            else
              c.width
          }
      )
      // Narrower columns while measuring may have moved a scroll position
      scrollers.foreach { (s, left) =>
        if s.scrollLeft != left then
          s.scrollLeft = left
      }
    end if

  end fitColumns

  // Measure the columns when a hidden table shows, and again when a web font loads
  private def refitColumns(el: dom.HTMLElement): Cancelable =
    // In a frame, as other widths may resize the observed box
    val ro = AnyRealm.resizeObserver(
      el,
      (_, _) =>
        if contentWidths.isEmpty then
          AnyRealm.windowOf(el).requestAnimationFrame(_ => fitColumns(el, Nil)): Unit
    )
    ro.observe(el)
    val fonts = AnyRealm.documentOf(el).asInstanceOf[js.Dynamic].fonts
    val onFonts: js.Function1[dom.Event, Unit] =
      _ =>
        contentWidths = Nil
        fitColumns(el, Nil)
    // Absent outside browsers
    val hasFonts = !js.isUndefined(fonts)
    if hasFonts then
      fonts.addEventListener("loadingdone", onFonts)
    Cancelable { () =>
      ro.disconnect()
      if hasFonts then
        fonts.removeEventListener("loadingdone", onFonts)
    }

  // Keep widgets in body cells out of the tab order as rows render, and bring the focus back to
  // the grid when the row of a focused widget scrolls out and unmounts
  private def watchCells(el: dom.HTMLElement): Cancelable =
    val inCell = s".uni-list__spacer .uni-table__cell :is(${Focus.focusableSelector})"
    def demote(root: dom.Element): Unit =
      (Seq(root).filter(_.matches(inCell)) ++ root.querySelectorAll(inCell).toSeq).foreach(
        _.setAttribute("tabindex", "-1")
      )
    demote(el)
    val observer = dom.MutationObserver { (records, _) =>
      // The rows that were added, or whose cells got other content
      val changed =
        for
          r <- records.toSeq
          if r.addedNodes.length > 0
          n   <- r.target +: r.addedNodes.toSeq
          row <-
            n match
              case AnyRealm.Element(e) =>
                Option(e.closest(".uni-list__row"))
              case _ =>
                None
          if row.isConnected
        yield row
      fitColumns(el, changed.distinct)
      records.foreach(
        _.addedNodes
          .toSeq
          .foreach {
            case AnyRealm.Element(n) =>
              demote(n)
            case _ =>
          }
      )
      widget
        .filterNot(el.contains)
        .foreach { _ =>
          widget = None
          val doc     = AnyRealm.documentOf(el)
          val focused = Option(doc.activeElement)
          if focused.forall(f => (f eq doc.body) || !f.isConnected) then
            el.focus()
        }
    }
    observer.observe(
      el,
      js.Dynamic.literal(childList = true, subtree = true).asInstanceOf[dom.MutationObserverInit]
    )
    val onFocusIn: js.Function1[dom.Event, Unit] =
      e =>
        widget =
          e.target match
            case AnyRealm.Element(t)
                if (t ne el) && t.closest(".uni-list__spacer .uni-table__cell") != null =>
              keepAligned(el, t)
              Some(t)
            case _ =>
              None
    el.addEventListener("focusin", onFocusIn)
    val stopRefits =
      if gridStyle then
        refitColumns(el)
      else
        Cancelable.empty
    Cancelable { () =>
      observer.disconnect()
      stopRefits.cancel
      el.removeEventListener("focusin", onFocusIn)
      widget = None
    }

  end watchCells

  // A focused widget in a clipped cell makes the browser scroll the row or cell, which have
  // `overflow: hidden`, out of line with the header. Undo that, and scroll the table instead.
  private def keepAligned(el: dom.HTMLElement, widget: dom.Element): Unit =
    var n = widget.parentNode
    while n != null && (n ne el) do
      n match
        case AnyRealm.HTMLElement(h) if h.scrollLeft != 0 =>
          h.scrollLeft = 0
        case _ =>
      n = n.parentNode
    Option(widget.closest(".uni-table__cell"))
      .flatMap(c => Option(c.getAttribute("aria-colindex")).flatMap(_.toIntOption))
      .foreach(i => revealColumn(el, i - 1, inScrollArea = false))

  private def writeSort(c: Column[A], cause: ChangeCause): Unit =
    ChangeGate.write(sort, "sort", DataTable.nextSort(sort.get, c.id), cause, changeHandler): Unit

  private def onKey(e: dom.KeyboardEvent): Boolean =
    val toRow  = e.ctrlKey || e.metaKey
    val rowEnd = e.key == "Home" || e.key == "End"
    // Left or Right with a modifier (Alt+Left is Back in some browsers) belong to the app. Home and
    // End are handled here, so the list never reads them as a row jump without Ctrl or ⌘, except
    // Shift with Home or End in a multiple selection: rows are what it selects, so the list extends
    // the selection to the first or last row and the column stays.
    if !rowEnd && (e.altKey || e.shiftKey || toRow) then
      false
    else if rowEnd && e.shiftKey && !toRow && !e.altKey && selectable && multiSelected.nonEmpty then
      false
    else
      DataTable.nextColumn(e.key, activeColumn.get, columns.size, TextDirection.mirrors(e)) match
        case Some(c) =>
          if c != activeColumn.get then
            activeColumn := c
          e.currentTarget match
            case AnyRealm.HTMLElement(el) =>
              revealColumn(el, c)
            case _ =>
          // Ctrl+Home and Ctrl+End also move the row, through the list's own Home and End
          !(toRow && rowEnd)
        case None =>
          false

  // Scroll a table wider than its box, and then a ScrollArea around the table, so that column `c`
  // is in view. The header cell has the same track as the column's cells and is always rendered.
  // Without `inScrollArea` the area stays: scrolling it as a mouse press focuses a widget would
  // move the widget from under the pointer before the click.
  private def revealColumn(el: dom.HTMLElement, c: Int, inScrollArea: Boolean = true): Unit =
    Option(
      el.querySelector(
        s":scope > .uni-table__header > .uni-table__header-row > :nth-child(${c + 1})"
      )
    ).foreach { cell =>
      def reveal(box: dom.HTMLElement): Unit =
        val rect = cell.getBoundingClientRect()
        val left = rect.left - box.getBoundingClientRect().left + box.scrollLeft
        Windowing
          .revealSpan(left, rect.width, box.scrollLeft, box.clientWidth)
          .foreach(x => box.scrollLeft = x)
      reveal(el)
      el.closest(".uni-scroll-area__view") match
        case AnyRealm.HTMLElement(view) if inScrollArea =>
          reveal(view)
        case _ =>
    }

  private def cellClass(c: Column[A]): String =
    if c.end then
      "uni-table__cell uni-table__cell--end"
    else
      "uni-table__cell"

  // All rows sorted, then the preview's first rows unless the user expanded them.
  // `flatMap`, not `join`: it subscribes to the sort anew after each `rows` value, so rows derived
  // from the sort always come before the sort itself, and are never ordered by the wrong one.
  private val shown: Rx[Seq[A]] = rows.flatMap { xs =>
    contentWidths = Nil
    Rx.join(sort, toggled)
      .map { (by, _) =>
        val open = expandedRows.exists(DataTable.sameRows(_, xs))
        // Other rows start folded, and the expanded ones are let go
        if !open then
          expandedRows = None
        val p = DataTable.Preview(xs, previewRows, open)
        preview := p
        // The footer went away under the active cell
        if !p.hasFooter && onFooter.get then
          onFooter := false
        val all = DataTable.sortRows(xs, columns, by)
        if p.expanded then
          all
        else
          previewRows.fold(all)(all.take)
      }
  }

  // The footer row below the rows, hidden while every row shows without a preview
  private def footer(core: => ListCore[A, K]): RxElement = div(
    role                     -> "rowgroup",
    cls                      -> "uni-list__footer uni-table__footer",
    data("slot")             -> "data-table-footer",
    wvlet.uni.dom.all.hidden -> preview.map(!_.hasFooter),
    div(
      role         -> "row",
      cls          -> "uni-table__footer-row",
      ariaRowindex -> preview.map(p => (p.shown + 2).toString),
      div(
        id             -> footerCellId,
        role           -> "gridcell",
        cls            -> "uni-table__footer-cell",
        ariaColspan    -> columns.size.toString,
        data("active") -> onFooter.map(Option.when(_)("true")),
        // As on the header, a click makes the cell active and the grid keeps the keys
        EventListenerBinding(
          "click",
          _ =>
            enterFooter(core)
            core.container.filterNot(c => c eq AnyRealm.activeElementOf(c)).foreach(_.focus())
        ),
        button(
          tpe          -> "button",
          cls          -> "uni-table__more",
          data("slot") -> "data-table-more",
          // Enter or Space on the active footer cell presses it, so it is no tab stop
          tabindex -> "-1",
          EventListenerBinding("click", _ => toggleRows(preview.get)),
          preview.map(DataTable.footerText)
        )
      )
    )
  )

  private def footerActions: Seq[AgentAction] = Some(preview.get)
    .filter(_.hasFooter)
    .toSeq
    .map { p =>
      if p.expanded then
        AgentAction("showFewerRows", s"Show only the first ${p.shown} rows again")(() =>
          toggleRows(p)
        )
      else
        AgentAction("showAllRows", s"Show all ${p.total} rows")(() => toggleRows(p))
    }

  private def subtitleId(i: Int): String = s"${tableId}-subtitle-${i}"

  // The header's label, and its subtitle on a second line. The subtitle is left out of the name
  // (`aria-hidden`, and the header's `aria-label`) and describes the header instead.
  private def heading(c: Column[A], i: Int): DomNode =
    c.subtitle match
      case None =>
        span(c.header)
      case Some(sub) =>
        span(
          cls          -> "uni-table__heading",
          data("slot") -> "data-table-heading",
          span(cls -> "uni-table__label", c.header),
          span(
            id           -> subtitleId(i),
            cls          -> "uni-table__subtitle",
            data("slot") -> "data-table-subtitle",
            ariaHidden   -> "true",
            sub
          )
        )

  private def headerCell(core: => ListCore[A, K])(c: Column[A], i: Int): RxElement =
    // With a subtitle, the element the label names (the sort button, or else the header cell) takes
    // the label as its name and the subtitle as its description
    val describedBy = c
      .subtitle
      .map(_ => DomNode.group(ariaLabel -> c.header, ariaDescribedby -> subtitleId(i)))
      .getOrElse(DomNode.empty)
    val state = sort.map {
      case Some(SortBy(c.id, d)) =>
        Some(d)
      case _ =>
        None
    }
    div(
      id             -> headerCellId(i),
      role           -> "columnheader",
      cls            -> cellClass(c),
      data("slot")   -> "data-table-header-cell",
      ariaColindex   -> (i + 1).toString,
      data("active") ->
        Rx.join(onHeader, activeColumn)
          .map { (h, ac) =>
            Option.when(h && ac == i)("true")
          },
      // A click makes the header cell active, and the grid keeps the keys
      EventListenerBinding(
        "click",
        _ =>
          enterHeader(core, i)
          core.container.filterNot(c => c eq AnyRealm.activeElementOf(c)).foreach(_.focus())
      ),
      c.ordering match
        case None =>
          Seq[DomNode](describedBy, heading(c, i))
        case Some(_) =>
          Seq[DomNode](
            ariaSort ->
              state.map {
                case Some(SortDirection.Ascending) =>
                  "ascending"
                case Some(SortDirection.Descending) =>
                  "descending"
                case None =>
                  "none"
              },
            button(
              tpe          -> "button",
              cls          -> "uni-table__sort",
              data("slot") -> "data-table-sort",
              // Enter or Space on the active header cell sorts, so the button is no tab stop
              tabindex -> "-1",
              EventListenerBinding(
                "click",
                e => writeSort(c, ChangeCause.of(ChangeReason.Press, e))
              ),
              describedBy,
              heading(c, i),
              span(
                cls               -> "uni-table__sort-icon",
                ariaHidden        -> "true",
                data("direction") ->
                  state.map(
                    _.map {
                      case SortDirection.Ascending =>
                        "asc"
                      case SortDirection.Descending =>
                        "desc"
                    }
                  )
              )
            )
          )
    )

  end headerCell

  private def sortActions: Seq[AgentAction] =
    val sortable = columns.filter(_.ordering.isDefined)
    val choices  = sortable.flatMap(c => Seq(s"${c.id} ascending", s"${c.id} descending"))
    if sortable.isEmpty then
      Nil
    else
      Seq(
        AgentAction.choice("sort", "Sort the rows by a column", choices) { i =>
          val direction =
            if i % 2 == 0 then
              SortDirection.Ascending
            else
              SortDirection.Descending
          ChangeGate.write(
            sort,
            "sort",
            Some(SortBy(sortable(i / 2).id, direction)),
            AgentAction.cause(ChangeReason.Press),
            changeHandler
          ): Unit
        }
      )

  override def render: RxElement =
    // Lazy, so each cell can take its id from the list that renders it
    lazy val core: ListCore[A, K] = ListCore[A, K](
      shown,
      key,
      rowHeight,
      VirtualList.defaultOverscan,
      containerClass = Seq(
        Some("uni-table"),
        Option.when(centerHeaders)("uni-table--center-headers"),
        Option.when(gridStyle)("uni-table--grid"),
        Option.when(autoHeightRows.nonEmpty)("uni-list--auto-height")
      ).flatten.mkString(" "),
      agentKind = "table",
      agentActions = () => sortActions ++ footerActions,
      containerAttrs = Seq(
        role -> "grid",
        label.map(ariaLabel -> _).getOrElse(DomNode.empty),
        ariaColcount -> columns.size.toString,
        // The rows the keys reach: the header, the rows shown, and the footer
        ariaRowcount ->
          preview.map(p =>
            (
              p.shown + 1 + (
                if p.hasFooter then
                  1
                else
                  0
              )
            ).toString
          ),
        OnMount(watchCells)
      ),
      containerStyle = s"--uni-table-columns: ${columns.map(_.width).mkString(" ")}",
      spacerAttrs = Seq(role -> "rowgroup"),
      rowRole = "row",
      // The header is row 1
      rowAttrs = (_, i, _) => ariaRowindex -> i.map(n => (n + 2).toString),
      renderRow =
        a =>
          columns
            .zipWithIndex
            .map { (c, i) =>
              val k = key(a)
              div(
                id             -> core.cellId(k, i),
                role           -> "gridcell",
                cls            -> cellClass(c),
                data("slot")   -> "data-table-cell",
                ariaColindex   -> (i + 1).toString,
                data("active") ->
                  Rx.join(core.activeKey, activeColumn)
                    .map { (ak, ac) =>
                      if ak.contains(k) && ac == i then
                        Some("true")
                      else
                        None
                    },
                cells
                  .filter(_ => selectable)
                  .map(s => ariaSelected -> s.isSelected(CellKey(k, c.id)).map(_.toString))
                  .getOrElse(DomNode.empty),
                // The row's click handler then selects the row, or this cell
                EventListenerBinding(
                  "click",
                  e =>
                    // Before this cell becomes the active one, where a range may start
                    if e.asInstanceOf[dom.MouseEvent].shiftKey then
                      extendRange(core, CellKey(k, c.id), ChangeCause.of(ChangeReason.ItemPress, e))
                    onHeader     := false
                    onFooter     := false
                    activeColumn := i
                ),
                c.cell(a)
              )
            },
      selection =
        if !selectable then
          ListSelection.Off()
        else
          cells.fold(multiSelected.fold(ListSelection.Single(selected))(ListSelection.Multi(_)))(
            s =>
              ListSelection.Cell(
                s,
                column = () => columns.lift(activeColumn.get).map(_.id),
                columns = columns.map(c => (c.id, c.header))
              )
          )
      ,
      onSelect = onSelectFn,
      changeHandler = changeHandler,
      slot = "data-table",
      typeaheadLabel = None,
      itemLabel = rowLabel,
      agentConfirm = agentConfirm,
      extraKey = (e, _, _) => onKey(e),
      header = div(
        role         -> "rowgroup",
        cls          -> "uni-table__header",
        data("slot") -> "data-table-header",
        div(
          role         -> "row",
          cls          -> "uni-table__header-row",
          ariaRowindex -> "1",
          columns.zipWithIndex.map(headerCell(core))
        )
      ),
      activeCell = activeColumn.map(c => Option.when(columns.nonEmpty)(c)),
      reorderable = reorderable,
      reorderEnabled = Reorder.Enabled.when(sort)(_.isEmpty),
      firstKey = firstKey,
      beforeFocus = () => beforeFocus(),
      headerActive = onHeader,
      headerCellId = headerCellId,
      footer = footer(core),
      footerActive = onFooter,
      footerCellId = footerCellId,
      autoHeightRows = autoHeightRows,
      rowHeightOf = rowHeights,
      measureRows = measureRows,
      alsoWrites = Seq(sort)
    )
    list = Some(core)
    core

  end render

end DataTable

object DataTable:
  // `new` is required in this file: the `apply` below replaces the constructor proxy
  def apply[A, K](rows: Rx[Seq[A]], key: A => K, columns: Seq[Column[A]]): DataTable[A, K] =
    new DataTable(
      rows,
      key,
      columns,
      label = None,
      sort = Rx.variable(None),
      selected = Rx.variable(None),
      onSelectFn = _ => (),
      rowHeight = 32,
      changeHandler = ChangeGate.noHandler,
      multiSelected = None,
      reorderable = None,
      rowLabel = None,
      agentConfirm = None,
      cells = None,
      selectable = true,
      centerHeaders = false,
      previewRows = None,
      autoHeightRows = None,
      rowHeights = None,
      gridStyle = false,
      measureRows = false
    )

  /**
    * How a [[DataTable.withPreviewRows]] preview stands for `rows`: `shown` of `total` rows show,
    * and `expanded` once the user asked for all of them.
    */
  // Not a case class: comparing two of them would compare every row
  private[ui] class Preview[A](
      val rows: Seq[A],
      val previewRows: Option[Int],
      val expanded: Boolean
  ):
    def total: Int         = rows.size
    def hasFooter: Boolean = previewRows.exists(total > _)
    def shown: Int         =
      previewRows match
        case Some(n) if !expanded =>
          math.min(n, total)
        case _ =>
          total

  // Rows compared by value: an `rx.map(...)` gives each subscriber its own copy of the same rows,
  // so the footer and the list would disagree on identity
  private[ui] def sameRows(a: Seq[?], b: Seq[?]): Boolean = (a eq b) || a == b

  /** The footer's text: "+1,234 more rows" in a preview, "Show fewer rows" once expanded. */
  private[ui] def footerText(p: Preview[?]): String =
    if p.expanded then
      "Show fewer rows"
    else
      val more = p.total - p.shown
      if more == 1 then
        "+1 more row"
      else
        f"+${more}%,d more rows"

  /**
    * The active column after `key` in a row of `count` cells: Left and Right move by one and stop
    * at the ends, and Home and End go to the first and last cell. With `rtl`, the table is laid out
    * right to left, so Left moves toward the last cell.
    */
  def nextColumn(key: String, current: Int, count: Int, rtl: Boolean = false): Option[Int] =
    if count <= 0 then
      None
    else
      TextDirection.logicalKey(key, rtl) match
        case "ArrowLeft" =>
          Some(math.max(current - 1, 0))
        case "ArrowRight" =>
          Some(math.min(current + 1, count - 1))
        case "Home" =>
          Some(0)
        case "End" =>
          Some(count - 1)
        case _ =>
          None

  // The widest column withGridStyle makes for its content; a longer text is cut off
  private val maxContentWidth = 400

  // Focus without the browser's own scrolling, which would scroll a clipped row; the table reveals
  // the cell's column itself
  private def focusInPlace(w: dom.HTMLElement): Unit =
    w.asInstanceOf[js.Dynamic].focus(js.Dynamic.literal(preventScroll = true)): Unit

  /** The widgets in `cell` that Enter or F2 moves into, in document order. */
  private[ui] def widgetsIn(cell: dom.Element): Seq[dom.HTMLElement] = cell
    .querySelectorAll(DataTable.widgetSelector)
    .toSeq
    .collect { case AnyRealm.HTMLElement(h) =>
      h
    }

  // Focus.focusableSelector, plus the widgets the table took out of the tab order
  private val widgetSelector: String = Focus
    .focusableSelector
    .replace(":not([tabindex=\"-1\"])", "")

  /** The sort after a click on `column`'s header: ascending, then descending, then none. */
  def nextSort(current: Option[SortBy], column: String): Option[SortBy] =
    current match
      case Some(SortBy(`column`, SortDirection.Ascending)) =>
        Some(SortBy(column, SortDirection.Descending))
      case Some(SortBy(`column`, SortDirection.Descending)) =>
        None
      case _ =>
        Some(SortBy(column, SortDirection.Ascending))

  /** `rows` in the order `sort` asks for; unknown or unsortable columns keep the given order. */
  def sortRows[A](rows: Seq[A], columns: Seq[Column[A]], sort: Option[SortBy]): Seq[A] = sort
    .flatMap(s => columns.find(_.id == s.column).flatMap(_.ordering).map(o => (s, o)))
    .map { (s, o) =>
      s.direction match
        case SortDirection.Ascending =>
          rows.sorted(using o)
        case SortDirection.Descending =>
          rows.sorted(using o.reverse)
    }
    .getOrElse(rows)

end DataTable
