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
import wvlet.uni.dom.AnyRealm
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Rx, RxVar}
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentInputError, AgentRegistry, UiItem}
import wvlet.uni.ui.base.*

import scala.collection.mutable
import scala.language.implicitConversions
import scala.scalajs.js

/**
  * The windowed, keyboard-driven list under [[VirtualList]], [[Tree]], and [[DataTable]]. It
  * renders only the rows in view (plus `overscan` on each side) inside a spacer as tall as the
  * whole list, keyed with `each`, so scrolling adds and removes rows without rebuilding the rest.
  *
  * Focus stays on the scroll container, and `aria-activedescendant` names the active row: the arrow
  * keys, Home, End, PageUp, PageDown, and typing a letter move it, scrolling it into view. Enter,
  * Space, or a click selects a row; during a typeahead search Space is part of the search. Keys
  * from elements inside a row (a button in a cell) are left alone.
  *
  * With [[ListSelection.Multi]] the selection is a set of keys, kept by a [[Selection]]: a click
  * selects one row, Shift or Ctrl (⌘) with a click extends or toggles, Shift with a navigation key
  * extends from the anchor, Space toggles the active row, Ctrl+A selects all, and Escape clears.
  * Enter and a plain click still run `onSelect`.
  *
  * @param header
  *   content above the rows inside the scroll container, such as a table's sticky header row; the
  *   rows' windowing starts below it
  * @param rowAttrs
  *   extra attributes for a row, given its item, its live index in `items`, and the live number of
  *   items
  * @param extraKey
  *   handles a key before the default navigation, given the key event, the active index (-1 for
  *   none), and a function that moves to an index; true when it handled the key
  * @param activeCell
  *   the active cell within the active row, for a grid; `aria-activedescendant` then names that
  *   cell (`cellId`) instead of the row
  * @param reorderable
  *   the variable `items` shows, to let the user reorder the rows: each rendered row becomes a
  *   [[Reorder.item]], and Alt+Arrow, Alt+Home, and Alt+End move the active row (with the
  *   selection, when it is selected) by key, so they work on rows scrolled out of view too
  * @param reorderEnabled
  *   off while the rows can't be moved, as in a sorted table
  * @param firstKey
  *   handles a key before anything else, including keys from controls inside a row; true when it
  *   handled the key. A grid uses it for its header row and to move into and out of cell widgets
  * @param beforeFocus
  *   runs when the list takes the focus, before it picks a start row
  * @param headerActive
  *   true while a header cell is active instead of a row, in the column `activeCell` names;
  *   `aria-activedescendant` then names `headerCellId` of it, and focus picks no row
  * @param footer
  *   content below the rows inside the scroll container, such as a table's "+N more rows" row, with
  *   the class `uni-list__footer`; the rows' windowing ends above it
  * @param footerActive
  *   true while the footer's cell `footerCellId` is active instead of a row
  * @param autoHeightRows
  *   with a row count, the list is as tall as its header, its rows up to that count, its footer,
  *   and its horizontal scrollbar; it writes that height to `--uni-list-auto-height`, which the
  *   class `uni-list--auto-height` reads
  * @param rowHeightOf
  *   the height of each row in pixels, in place of `rowHeight` for all
  * @param measureRows
  *   rows are as tall as their content, and at least `rowHeight`; `rowHeightOf`, or else
  *   `rowHeight`, is then the estimate for rows that were not rendered yet
  */
private[ui] class ListCore[A, K](
    items: Rx[Seq[A]],
    key: A => K,
    rowHeight: Int,
    overscan: Int,
    containerClass: String,
    containerAttrs: Seq[DomNode],
    containerStyle: String,
    spacerAttrs: Seq[DomNode],
    rowRole: String,
    rowAttrs: (A, Rx[Int], Rx[Int]) => DomNode,
    renderRow: A => DomNode,
    selection: ListSelection[K],
    onSelect: A => Unit,
    typeaheadLabel: Option[A => String],
    extraKey: (dom.KeyboardEvent, Int, Int => Unit) => Boolean,
    header: DomNode,
    activeCell: Rx[Option[Int]] = Rx.const(None),
    changeHandler: ChangeHandler = ChangeGate.noHandler,
    slot: String = "list",
    agentKind: String = "list",
    agentActions: () => Seq[AgentAction] = () => Nil,
    reorderable: Option[RxVar[Seq[A]]] = None,
    reorderEnabled: Reorder.Enabled = Reorder.Enabled.always,
    // The text that names an item for agents and reorder announcements; typeahead text, then the
    // key, when absent
    itemLabel: Option[A => String] = None,
    // The question an agent's selection change must ask the human first, for a row it adds or drops
    agentConfirm: Option[A => Option[String]] = None,
    firstKey: dom.KeyboardEvent => Boolean = _ => false,
    beforeFocus: () => Unit = () => (),
    headerActive: RxVar[Boolean] = Rx.variable(false),
    headerCellId: Int => String = i => s"header-${i}",
    footer: DomNode = DomNode.empty,
    footerActive: RxVar[Boolean] = Rx.variable(false),
    footerCellId: String = "",
    autoHeightRows: Option[Int] = None,
    rowHeightOf: Option[A => Int] = None,
    measureRows: Boolean = false,
    // Other state the component around this list writes, such as a table's sort
    alsoWrites: Seq[RxVar[?]] = Nil
) extends RxElement:

  private val listId = Ids.next("uni-list")
  private val active = Rx.variable(Option.empty[K])
  // (first row in view, rows that fit); a guess until the container is measured
  private val viewport = Rx.variable((0, 30))
  private val window   = Rx.variable(ListCore.Window(count = 0, height = 0, above = 0))
  private val index    = Rx.variable(Map.empty[K, Int])
  private val ids      = mutable.Map.empty[K, String]

  // The latest list, for keyboard moves; kept in step by the rendered rows
  private var current: Seq[A]                    = Seq.empty
  private var layout: RowLayout                  = layoutOf(current)
  private val typeahead                          = Typeahead()
  private var root: Option[dom.HTMLElement]      = None
  private var spacer: Option[dom.Element]        = None
  private var footerEl: Option[dom.HTMLElement]  = None
  private var resize: Option[dom.ResizeObserver] = None

  // With measureRows: the heights measured so far, and the rows on screen at the last measurement
  private val measured          = mutable.Map.empty[K, Double]
  private var shownRows: Set[K] = Set.empty
  private var observed          = Set.empty[dom.Element]
  private var firstRendered     = 0
  private var rendered          = IndexedSeq.empty[A]
  private var inResizeObserver  = false
  private var measurePending    = false
  private var rowsChanged       = false

  private val multi: Option[Selection[K]] =
    selection match
      case ListSelection.Multi(keys) =>
        Some(Selection(keys).onChange(changeHandler))
      case _ =>
        None

  // The name of an item for agents and reorder announcements
  private val nameOf: A => String = itemLabel
    .orElse(typeaheadLabel)
    .getOrElse(a => String.valueOf(key(a)))

  private val reorder: Option[Reorder[K]] = reorderable.map { o =>
    val r = Reorder
      .by(o, label = nameOf)(key)
      .onChange(changeHandler)
      .enabledWhen(reorderEnabled)
      // Every displayed row counts, even far outside the window; rows a filter hides don't
      .showing(k => index.get.contains(k))
    selection match
      case ListSelection.Multi(keys) =>
        r.withSelection(keys)
      case _ =>
        r
  }

  // Rows carry no aria-selected while a grid selects cells
  private def isSelected(k: K): Option[Rx[Boolean]] =
    selection match
      case ListSelection.Single(s) =>
        Some(s.map(_.contains(k)))
      case ListSelection.Multi(keys) =>
        Some(keys.map(_.contains(k)))
      case ListSelection.Cell(_, _, _) | ListSelection.Off() =>
        None

  // A grid whose user can select several cells
  private def selectsCells: Boolean =
    selection match
      case ListSelection.Cell(s, _, _) =>
        s.multiple
      case _ =>
        false

  /** The keys of the rows as last rendered. */
  private[ui] def order: Seq[K] = current.map(key)

  private def rowId(k: K): String = ids.getOrElseUpdate(k, Ids.next(s"${listId}-row"))

  /** The id of cell `i` in row `k`, which a grid's cells use for `aria-activedescendant`. */
  private[ui] def cellId(k: K, i: Int): String = s"${rowId(k)}-cell-${i}"

  /** The key of the highlighted row. */
  private[ui] def activeKey: Rx[Option[K]] = active

  /** The key of the highlighted row now. */
  private[ui] def activeNow: Option[K] = active.get

  /** Highlight row `k` (or none) without scrolling, as focus does. */
  private[ui] def setActive(k: Option[K]): Unit =
    if active.get != k then
      active := k

  /** The index of the highlighted row in the list, or -1. */
  private[ui] def activeRowIndex: Int = activeIndex

  /** The list as last rendered. */
  private[ui] def rows: Seq[A] = current

  /** The index of row `k`, if the list has it. */
  private[ui] def indexOf(k: K): Option[Int] = index.get.get(k)

  /** The keys of the rows from `a` to `b`, in either direction, if the list has both. */
  private[ui] def rowsBetween(a: K, b: K): Option[Seq[K]] =
    for
      i <- indexOf(a)
      j <- indexOf(b)
    yield current.slice(math.min(i, j), math.max(i, j) + 1).map(key)

  /** The scroll container, while mounted. */
  private[ui] def container: Option[dom.HTMLElement] = root

  private def layoutOf(xs: Seq[A]): RowLayout =
    rowHeightOf match
      case _ if measureRows =>
        val estimate = rowHeightOf.getOrElse((_: A) => rowHeight)
        RowLayout.Measured(xs.view.map(a => measured.getOrElse(key(a), estimate(a).toDouble)))
      case Some(f) =>
        RowLayout.Variable(xs.view.map(f))
      case None =>
        RowLayout.Fixed(rowHeight)

  private def sync(xs: Seq[A]): Unit =
    if xs ne current then
      current = xs
      val idx = xs.iterator.map(key).zipWithIndex.toMap
      measured.filterInPlace((k, _) => idx.contains(k))
      layout = layoutOf(xs)
      measureLater()
      ids.filterInPlace((k, _) => idx.contains(k))
      index := idx
      if active.get.exists(k => !idx.contains(k)) then
        active := None

  /** Where the rows start: the height of the header above them. */
  private def rowsTop(el: dom.HTMLElement): Double = spacer
    .collect { case AnyRealm.HTMLElement(s) =>
      s.offsetTop
    }
    .getOrElse(0.0)

  // The footer's height; 0 while it is hidden
  private def footerHeight: Double = footerEl.map(_.offsetHeight).getOrElse(0.0)

  /** The space rows have: the container's height minus the header above and the footer below. */
  private def viewportHeight(el: dom.HTMLElement): Double = math.max(
    0.0,
    el.clientHeight - rowsTop(el) - footerHeight
  )

  private var heightPending = false

  // The height withAutoHeight asks for: the header, the rows up to the count, the footer, and the
  // rest of the box (borders and a horizontal scrollbar). The header and footer come from their
  // boxes, which keep the fraction a subtitle's line height gives and offsetTop rounds away; divided
  // by the box's scale, as under a transformed ancestor they are in screen pixels.
  private def autoHeightOf(el: dom.HTMLElement): String =
    val box   = el.getBoundingClientRect()
    val scale =
      if el.offsetHeight > 0 && box.height > 0 then
        box.height / el.offsetHeight
      else
        1.0
    val header = spacer
      .map(s => (s.getBoundingClientRect().top - box.top) / scale - el.clientTop + el.scrollTop)
      .getOrElse(0.0)
    val foot  = footerEl.map(_.getBoundingClientRect().height / scale).getOrElse(0.0)
    val rows  = layout.top(math.min(current.size, autoHeightRows.getOrElse(0)))
    val frame = el.offsetHeight - el.clientHeight
    s"${math.ceil(header + rows + foot + frame).toInt}px"

  // Sets an auto height in the next frame, once the rows and the footer have rendered; resizing the
  // box inside its resize observer's callback would be a resize loop. The observer then measures
  // the rows' new space.
  private def fitHeight(): Unit =
    if autoHeightRows.nonEmpty && !heightPending then
      heightPending = true
      root
        .fold(dom.window)(AnyRealm.windowOf)
        .requestAnimationFrame { _ =>
          heightPending = false
          root.foreach { el =>
            val v = autoHeightOf(el)
            if el.style.getPropertyValue("--uni-list-auto-height") != v then
              el.style.setProperty("--uni-list-auto-height", v)
          }
        }

  private def measure(): Unit = root.foreach { el =>
    updateViewport(el)
    if measureRows then
      settleRows(el)
  }

  private def updateViewport(el: dom.HTMLElement): Unit =
    val v = layout.inView(el.scrollTop, viewportHeight(el))
    if v != viewport.get then
      viewport := v

  // Measure the rendered rows until the view needs no others. Real heights can bring in more rows,
  // which need measuring too; the bound is for content that never settles.
  private def settleRows(el: dom.HTMLElement): Unit =
    var rounds = 0
    while measureRendered(el) && rounds < ListCore.maxRounds do
      updateViewport(el)
      rounds += 1
    observeRows(el)

  // New rows are rendered after `items` emits, so measure them once that is done, before the paint
  private def measureLater(): Unit =
    if measureRows then
      rowsChanged = true
      if !measurePending then
        measurePending = true
        js.Promise
          .resolve[Unit](())
          .`then`[Unit] { _ =>
            measurePending = false
            measure()
          }

  // Take the heights of the rendered rows into the layout, and move the scroll position so that the
  // rows in view stay where they are. True when a height changed.
  private def measureRendered(el: dom.HTMLElement): Boolean =
    layout match
      case heights: RowLayout.Measured =>
        val rows    = renderedRows
        val win     = AnyRealm.windowOf(el)
        val changed = rows.flatMap { (i, k, row) =>
          // The fraction of a pixel counts: offsetHeight would round it away in every row. "auto"
          // while the list is hidden.
          win
            .getComputedStyle(row)
            .height
            .stripSuffix("px")
            .toDoubleOption
            .filter(h => math.abs(h - heights.height(i)) > 0.01)
            .map(h => (i, k, h))
        }
        val before = el.scrollTop
        // Decided on the old heights, which placed the rows the user sees
        val scrollAfter = scrollKeeper(heights, before, viewportHeight(el))
        changed.foreach { (i, k, h) =>
          heights.setHeight(i, h)
          measured(k) = h
        }
        shownRows = rows.iterator.map(_._2).toSet
        rowsChanged = false
        if changed.nonEmpty then
          placeRows(heights)
          val top = scrollAfter()
          if top != before then
            el.scrollTop = top
          fitHeight()
        changed.nonEmpty
      case _ =>
        false

  // The rendered rows with their indexes and keys. By id, since rows with a repeated key render once.
  private def renderedRows: Seq[(Int, K, dom.Element)] =
    val byId =
      rendered
        .iterator
        .map(key)
        .zipWithIndex
        .map((k, i) => rowId(k) -> (firstRendered + i, k))
        .toMap
    spacer.toSeq.flatMap(_.children.toSeq).flatMap(c => byId.get(c.id).map((i, k) => (i, k, c)))

  // Where to scroll once the heights have changed. The row at the top of the view stays, unless it
  // has just come into view from above: then the first row that was already there does, so the new
  // one grows upward.
  private def scrollKeeper(
      heights: RowLayout.Measured,
      scroll: Double,
      space: Double
  ): () => Double =
    if scroll <= 0 || heights.count == 0 then
      () => scroll
    else
      val last  = heights.count - 1
      val first =
        // scrollTop is in whole pixels, so less than one of a row is not in view
        heights.rowAt(scroll) match
          case i if i < last && heights.top(i + 1) - scroll < 1 =>
            i + 1
          case i =>
            i
      // Not from `current`, which may be a List of many thousand rows
      def wasShown(i: Int): Boolean = rendered
        .lift(i - firstRendered)
        .exists(a => shownRows.contains(key(a)))
      def keep(i: Int): () => Double =
        val past = scroll - heights.top(i)
        // A row that got shorter than what was scrolled past ends at the top edge
        () => heights.top(i) + math.min(past, heights.height(i))
      if rowsChanged || wasShown(first) then
        keep(first)
      else
        val inView = first + 1 to math.min(heights.rowAt(scroll + space), last)
        inView.find(wasShown) match
          case Some(i) =>
            keep(i)
          // A jump to the end stays at the end
          case None if scroll + space >= heights.top(heights.count) - 1 =>
            () => heights.top(heights.count) - space
          case None =>
            keep(first)

  // Later changes of the rendered rows' heights: an edit, a new width, a web font. While the observer
  // reports, a change of what it observes is a loop error: a removed row counts as resized to
  // nothing, so it is let go at once, and an added row waits for the next frame.
  private def observeRows(el: dom.HTMLElement): Unit = resize.foreach { ro =>
    val now = renderedRows.iterator.map(_._3).toSet
    (observed -- now).foreach(ro.unobserve)
    observed = observed & now
    val added = now -- observed
    if !inResizeObserver then
      added.foreach(ro.observe)
      observed = now
    else if added.nonEmpty then
      AnyRealm
        .windowOf(el)
        .requestAnimationFrame { _ =>
          if root.contains(el) then
            observeRows(el)
        }
  }

  private def observeAll(el: dom.HTMLElement): Unit =
    resize.foreach { ro =>
      ro.observe(el)
      // The header and the footer take room from the rows, also when only their own height
      // changes, as when a web font loads late
      el.children.toSeq.filterNot(c => spacer.exists(_ eq c)).foreach(ro.observe)
    }
    if measureRows then
      observeRows(el)

  // New heights can resize the list itself, through a scrollbar or a max-height. The observer can't
  // report that in the same frame, so measure again here and observe everything anew in the next.
  private def onResize(el: dom.HTMLElement): Unit =
    val before = (el.clientWidth, el.clientHeight)
    measure()
    if measureRows && (el.clientWidth, el.clientHeight) != before then
      measure()
      resize.foreach(_.disconnect())
      observed = Set.empty
      AnyRealm
        .windowOf(el)
        .requestAnimationFrame { _ =>
          if root.contains(el) then
            observeAll(el)
        }

  // The spacer's height, and the space above the first rendered row
  private def placeRows(heights: RowLayout.Measured): Unit =
    val w = ListCore.Window(
      heights.count,
      height = heights.top(heights.count),
      above = heights.top(firstRendered)
    )
    if w != window.get then
      window := w

  // How many rows PageUp or PageDown moves from row `i`: those in the view above or below it
  private def pageSize(key: String, i: Int): Int =
    root.fold(1) { el =>
      val from             = math.max(0, i)
      val space            = viewportHeight(el)
      def page: (Int, Int) =
        if key == "PageUp" then
          val first = layout.inView(layout.top(from) - space, space)._1
          (first, from - first)
        else
          (from, layout.inView(layout.top(from), space)._2 - 1)
      if measureRows then
        // Render and measure the page, or an estimate could skip rows the user has not seen. Rows in
        // view next to it stay rendered, and so keep their DOM nodes.
        var rounds = 0
        var more   = true
        while more && rounds < ListCore.maxRounds do
          val (first, count)    = page
          val (inView, visible) = layout.inView(el.scrollTop, space)
          val start             = math.min(first, inView)
          val end               = math.max(first + count + 1, inView + visible)
          viewport := (
            if end - start <= count + 1 + visible then
              (start, end - start)
            else
              (first, count + 1)
          )
          more = measureRendered(el)
          rounds += 1
        val size = page._2
        measure()
        size
      else
        page._2
    }

  /** The row that `key` moves to from row `i`, or None when it doesn't navigate. */
  private[ui] def nextIndex(key: String, i: Int): Option[Int] =
    val page =
      if current.nonEmpty && (key == "PageUp" || key == "PageDown") then
        pageSize(key, i)
      else
        1
    ListNavigation.nextIndex(key, i, current.size, page)

  private def activeIndex: Int = active.get.flatMap(index.get.get).getOrElse(-1)

  private[ui] def moveTo(i: Int): Unit = current
    .lift(i)
    .foreach { a =>
      root.foreach(reveal(_, i))
      active := Some(key(a))
    }

  // Scroll row `i` into view. Measuring the rows there can move it again, so repeat until it is in
  // view or the list scrolls no further.
  private def reveal(el: dom.HTMLElement, i: Int): Unit =
    var rounds = 0
    var more   = true
    while more do
      val before = el.scrollTop
      val target = Windowing.revealSpan(
        layout.top(i),
        layout.top(i + 1) - layout.top(i),
        before,
        viewportHeight(el)
      )
      target.foreach { top =>
        el.scrollTop = top
        more = el.scrollTop != before
        measure()
      }
      rounds += 1
      more = more && measureRows && target.nonEmpty && rounds < ListCore.maxRounds

  // Choosing the selected row again still runs onSelect, as before (to open it, say). A grid that
  // selects cells selects `column` of the row, else its active column.
  private def select(a: A, cause: ChangeCause, column: Option[String] = None): Unit =
    val accepted =
      selection match
        case ListSelection.Single(s) =>
          ChangeGate.write(s, "selected", Some(key(a)), cause, changeHandler)
        case ListSelection.Multi(_) =>
          multi.exists(_.select(key(a), cause))
        case ListSelection.Cell(s, active, _) =>
          column.orElse(active()).exists(c => s.select(CellKey(key(a), c), cause, changeHandler))
        // Nothing to select: the press only activates the row
        case ListSelection.Off() =>
          true
    if accepted then
      ChangeCause.during(cause)(onSelect(a))

  // With no anchor yet, a Shift range starts at the row that was active (index `from`)
  private def seedAnchor(sel: Selection[K], from: Int): Unit =
    if !sel.anchor.exists(index.get.contains) then
      sel.setAnchor(current.lift(from).map(key))

  // A click: Shift and Ctrl (⌘) extend or toggle a multiple selection; a plain click selects
  private def press(a: A, from: Int, e: dom.MouseEvent): Unit =
    multi match
      case Some(sel) if e.shiftKey || e.ctrlKey || e.metaKey =>
        if e.shiftKey then
          seedAnchor(sel, from)
        sel.press(key(a), order, e)
      case _ =>
        selection match
          // The grid's cell has extended its range to itself
          case ListSelection.Cell(s, _, _) if s.multiple && e.shiftKey =>
          case _                                                       =>
            select(a, ChangeCause.of(ChangeReason.ItemPress, e))

  // Move to row `n` and, with Shift in a multiple selection, extend the selection to it
  private def navigate(n: Int, from: Int, e: dom.KeyboardEvent): Unit =
    moveTo(n)
    multi
      .filter(_ => e.shiftKey)
      .foreach { sel =>
        seedAnchor(sel, from)
        current
          .lift(n)
          .foreach(a => sel.extendTo(key(a), order, ChangeCause.of(ChangeReason.NavigationKey, e)))
      }

  private def onKeyDown(e: dom.KeyboardEvent): Unit =
    // Keys typed into a control inside a row belong to that control
    val fromContainer = e.target eq e.currentTarget
    val handled       = !Keyboard.isComposing(e) && !e.defaultPrevented && firstKey(e)
    if handled then
      e.preventDefault()
    else if fromContainer && !Keyboard.isComposing(e) && !e.defaultPrevented then
      val i = activeIndex
      e.key match
        case " " if typeaheadLabel.nonEmpty && typeahead.joinsSearch(e) =>
          // Space inside a search is part of it ("new york"), not a selection
          e.preventDefault()
          typeaheadLabel.flatMap(label => typeahead.onKey(e, current.map(label), i)).foreach(moveTo)
        case " " if multi.nonEmpty =>
          // Space toggles the active row, and Shift+Space extends the selection to it
          current
            .lift(i)
            .foreach { a =>
              e.preventDefault()
              val cause = ChangeCause.of(ChangeReason.ItemPress, e)
              multi.foreach { sel =>
                if e.shiftKey then
                  sel.extendTo(key(a), order, cause)
                else
                  sel.toggle(key(a), cause)
              }
            }
        case "Enter" | " " =>
          current
            .lift(i)
            .foreach { a =>
              e.preventDefault()
              select(a, ChangeCause.of(ChangeReason.ItemPress, e))
            }
        case _ if moveByKey(i, e) =>
          ()
        case _ if extraKey(e, i, moveTo) =>
          e.preventDefault()
        case _ if multi.exists(_.onKey(e, order)) =>
          e.preventDefault()
        case k =>
          nextIndex(k, i)
            .map(n => (n, true))
            .orElse(
              typeaheadLabel
                .flatMap(label => typeahead.onKey(e, current.map(label), i))
                .map(n => (n, false))
            )
            .foreach { (n, isNavigation) =>
              e.preventDefault()
              if isNavigation then
                navigate(n, i, e)
              else
                moveTo(n)
            }
      end match
    end if

  end onKeyDown

  // Alt+Arrow, Alt+Home, or Alt+End on the active row: move it, then keep it in view
  private def moveByKey(i: Int, e: dom.KeyboardEvent): Boolean = reorder.exists { r =>
    current
      .lift(i)
      .map(key)
      .exists { k =>
        val handled = r.onMoveKey(k, e)
        if handled then
          index.get.get(k).foreach(moveTo)
        handled
      }
  }

  // Focusing the list shows where the keys will start: the selected row, else the first
  private def onFocus(): Unit =
    beforeFocus()
    if active.get.isEmpty && !headerActive.get && !footerActive.get then
      val start =
        selection match
          case ListSelection.Single(s) =>
            s.get.filter(index.get.contains)
          case ListSelection.Cell(s, _, _) =>
            s.focus.map(_.row).filter(index.get.contains)
          case ListSelection.Multi(keys) =>
            multi
              .flatMap(_.anchor)
              .filter(k => keys.get.contains(k) && index.get.contains(k))
              .orElse(order.find(keys.get.contains))
          case ListSelection.Off() =>
            None
      active := start.orElse(current.headOption.map(key))

  override def onMount(node: Any): Unit =
    node match
      case AnyRealm.HTMLElement(el) =>
        // The renderer can report one mount twice
        resize.foreach(_.disconnect())
        observed = Set.empty
        root = Some(el)
        heightPending = false
        spacer = Option(el.querySelector(":scope > .uni-list__spacer"))
        footerEl = Option(el.querySelector(":scope > .uni-list__footer")).collect {
          case AnyRealm.HTMLElement(f) =>
            f
        }
        measure()
        // A new width can add or drop a horizontal scrollbar, which an auto height takes in
        val ro = AnyRealm.resizeObserver(
          el,
          (_, _) =>
            inResizeObserver = true
            try onResize(el)
            finally inResizeObserver = false
            fitHeight()
        )
        resize = Some(ro)
        observeAll(el)
      case _ =>

  override def beforeUnmount: Unit =
    resize.foreach(_.disconnect())
    resize = None
    observed = Set.empty
    shownRows = Set.empty
    root = None
    spacer = None
    footerEl = None

  private def row(a: A): RxElement =
    val k = key(a)
    div(
      id           -> rowId(k),
      role         -> rowRole,
      cls          -> "uni-list__row",
      data("slot") -> s"${slot}-row",
      isSelected(k).map(s => ariaSelected -> s.map(_.toString)).getOrElse(DomNode.empty),
      data("active") ->
        active.map(x =>
          if x.contains(k) then
            Some("true")
          else
            None
        ),
      rowAttrs(a, index.map(_.getOrElse(k, -1)), window.map(_.count)),
      rowHeightOf
        .filterNot(_ => measureRows)
        .map(f => styleAttr += s"--uni-row-height: ${f(a)}px")
        .getOrElse(DomNode.empty),
      reorder.map { r =>
        DomNode.group(
          r.item(k),
          // A drag's pointerdown keeps the browser from focusing the list, as a click would
          EventListenerBinding(
            "pointerdown",
            _ => root.filterNot(r => r.contains(AnyRealm.activeElementOf(r))).foreach(_.focus())
          )
        )
      },
      EventListenerBinding(
        "click",
        e =>
          val from = activeIndex
          active := Some(k)
          press(a, from, e.asInstanceOf[dom.MouseEvent])
      ),
      renderRow(a)
    )

  end row

  private object agentBinding extends AgentBinding:
    override def kind: String                 = agentKind
    override def changeHandler: ChangeHandler = ListCore.this.changeHandler
    // Unlabeled, a list would take every row's text as its name
    override def namedByText: Boolean = false

    // Labels for the rows in `labelsOf`, rebuilt only when the rows change
    private var labelsOf: Seq[A]    = Seq.empty
    private var cached: Seq[String] = Seq.empty
    private def labels: Seq[String] =
      if labelsOf ne current then
        labelsOf = current
        cached = AgentBinding.itemLabels(current.map(nameOf))
      cached

    private def selectedKeys: Set[K] =
      selection match
        case ListSelection.Single(s) =>
          s.get.toSet
        case ListSelection.Multi(keys) =>
          keys.get
        case ListSelection.Cell(s, _, _) =>
          s.rows
        case ListSelection.Off() =>
          Set.empty

    override def states: Seq[AnyRef] =
      (
        selection match
          case ListSelection.Single(s) =>
            Some(s)
          case ListSelection.Multi(keys) =>
            Some(keys)
          case ListSelection.Cell(s, _, _) =>
            Some(s.variable)
          case ListSelection.Off() =>
            None
      ).toSeq ++ reorderable ++ alsoWrites

    // A cell is named by its row's label and its column's header: "list · Method"
    private def cellLabel(c: CellKey[?]): String =
      val header =
        selection match
          case ListSelection.Cell(_, _, columns) =>
            columns
              .collectFirst { case (c.column, h) =>
                h
              }
              .getOrElse(c.column)
          case _ =>
            c.column
      s"${format(c.row)} ${ListCore.cellSeparator} ${header}"

    override def format(v: Any): String =
      v match
        case Some(c: CellKey[?]) =>
          cellLabel(c)
        case c: CellKey[?] =>
          cellLabel(c)
        case Some(r: CellRange[?]) =>
          rangeLabel(r)
        case r: CellRange[?] =>
          rangeLabel(r)
        case Some(s: SortBy) =>
          s"${s.column} ${s.direction.toString.toLowerCase}"
        case _ =>
          formatKeys(v)

    // A range is named by its corners: "list · Method to get · Time"
    private def rangeLabel(r: CellRange[?]): String =
      if r.anchor == r.focus then
        cellLabel(r.focus)
      else
        s"${cellLabel(r.anchor)} to ${cellLabel(r.focus)}"

    private def formatKeys(v: Any): String =
      val keys: Iterable[Any] =
        v match
          case o: Option[?] =>
            o
          // The rows in a new order, from reorderable
          case rows: Seq[?] =>
            rows.map(a => key(a.asInstanceOf[A]))
          case s: Iterable[?] =>
            s
          case other =>
            Seq(other)
      // Only the changed keys are looked up, with the same (deduplicated) labels as `items`
      val idx = index.get.asInstanceOf[Map[Any, Int]]
      keys.map(k => idx.get(k).fold(String.valueOf(k))(labels)).mkString(", ")

    override def value: Option[String] =
      selection match
        case ListSelection.Cell(s, _, _) =>
          s.focus.map(_ => format(s.variable.get))
        case _ =>
          val keys = selectedKeys
          Option.when(keys.nonEmpty)(format(keys))

    override def items: Seq[UiItem] =
      val keys = selectedKeys
      labels.zip(current).map((l, a) => UiItem(l, keys.contains(key(a))))

    override def actions: Seq[AgentAction] =
      val choose =
        selection match
          case ListSelection.Cell(_, _, columns) =>
            AgentAction
              .text(
                "selectCell",
                s"Select a cell, as a click does: '<row label> ${ListCore
                    .cellSeparator} <column header>'"
              ) { v =>
                val (i, c) = findCell(v, columns)
                select(current(i), AgentAction.cause(ChangeReason.ItemPress), Some(c))
              }
              .withConfirm(v => agentConfirm.flatMap(guarded(_, v.map(ListCore.cellRow))))
          case _ =>
            AgentAction
              .choice("select", "Select a row, as a click does", labels)(i =>
                select(current(i), AgentAction.cause(ChangeReason.ItemPress))
              )
              .withConfirm(v => agentConfirm.flatMap(guarded(_, v)))
      choose +: (moveAction.toSeq ++ agentActions())

    // The row index and column id an agent's `selectCell` value names
    private def findCell(v: String, columns: Seq[(String, String)]): (Int, String) =
      val i = labels.indexOf(ListCore.cellRow(v))
      if i < 0 then
        throw AgentInputError(
          s"No row '${ListCore.cellRow(v)}'. Rows: ${labels
              .take(AgentAction.maxChoices)
              .mkString(", ")}"
        )
      val header = ListCore.cellColumn(v)
      val c      = columns
        .collectFirst { case (id, `header`) =>
          id
        }
        .getOrElse(
          throw AgentInputError(
            s"No column '${header}'. Columns: ${columns.map(_._2).mkString(", ")}"
          )
        )
      (i, c)

    // Selecting the row labeled `v` replaces the selection, as a plain click does: ask about the
    // first marked row that it adds or drops
    private def guarded(f: A => Option[String], v: Option[String]): Option[String] = v
      .map(labels.indexOf)
      .filter(_ >= 0)
      .flatMap { i =>
        val target = current(i)
        val before = selectedKeys
        val idx    = index.get
        val added  = Option.unless(before.contains(key(target)))(target)
        val gone   = before.filterNot(_ == key(target)).toSeq
        // A dropped row the list no longer shows (filtered out, or under a closed tree row) can't
        // be checked, so ask rather than let it go unseen
        val unseen = gone.count(k => !idx.contains(k))
        val rows   = (added.toSeq ++ gone.flatMap(idx.get).sorted.flatMap(current.lift))
        rows
          .iterator
          .flatMap(f)
          .nextOption()
          .orElse(
            Option.when(unseen > 0)(
              s"Change the selection, dropping ${unseen} selected row(s) not listed now?"
            )
          )
      }

    private def moveAction: Option[AgentAction] = reorder
      .filter(_.isEnabled)
      .map { r =>
        AgentAction.text(
          "move",
          "Move a row: '<row label> to <position>', where position 1 is the first row"
        ) { v =>
          val (target, to) = ListCore.parseMove(v, current.size)
          val i            = labels.indexOf(target)
          if i < 0 then
            throw AgentInputError(
              s"No row '${target}'. Rows: ${labels.take(AgentAction.maxChoices).mkString(", ")}"
            )
          r.moveTo(key(current(i)), to, AgentAction.cause(ChangeReason.Imperative))
        }
      }

  end agentBinding

  override def render: RxElement =
    val rows = items.flatMap { xs =>
      sync(xs)
      fitHeight()
      // Other heights put other rows at the same scroll position
      if rowHeightOf.nonEmpty || measureRows then
        root.foreach(updateViewport)
      viewport.map { v =>
        val (start, end) = Windowing.range(v._1, v._2, xs.size, overscan)
        firstRendered = start
        rendered = xs.slice(start, end).toIndexedSeq
        window := ListCore.Window(xs.size, height = layout.top(xs.size), above = layout.top(start))
        rendered
      }
    }
    div(
      cls -> (
        if measureRows then
          s"uni-list uni-list--measured ${containerClass}"
        else
          s"uni-list ${containerClass}"
      ),
      data("slot") -> slot,
      AgentRegistry.attach(agentBinding),
      tabindex  -> "0",
      styleAttr ->
        // Until it is measured, an auto height guesses a row for the header and one for the footer
        s"--uni-row-height: ${rowHeight}px; ${autoHeightRows
            .map(n => s"--uni-list-auto-height: ${(n + 2) * rowHeight}px; ")
            .getOrElse("")}${containerStyle}",
      ariaActivedescendant ->
        Rx.join(active, activeCell, headerActive, footerActive)
          .map { (a, c, h, f) =>
            if f then
              Some(footerCellId)
            else if h then
              c.map(headerCellId)
            else
              a.map(k => c.fold(rowId(k))(cellId(k, _)))
          },
      if multi.nonEmpty || selectsCells then
        ariaMultiselectable -> "true"
      else
        DomNode.empty
      ,
      containerAttrs,
      EventListenerBinding("scroll", _ => measure()),
      EventListenerBinding("focus", _ => onFocus()),
      EventListenerBinding("keydown", e => onKeyDown(e.asInstanceOf[dom.KeyboardEvent])),
      header,
      div(
        cls -> "uni-list__spacer",
        spacerAttrs,
        styleAttr -> window.map(w => s"height: ${w.height}px; padding-top: ${w.above}px"),
        each(rows)(key)(row)
      ),
      footer
    )

  end render

end ListCore

private[ui] object ListCore:
  /**
    * The spacer: how many rows the list has, their height, and the height above the first rendered.
    */
  case class Window(count: Int, height: Double, above: Double)

  // How often one step may measure rows and render others for them
  private val maxRounds = 20

  /** What separates the row label from the column header in a cell's agent label. */
  val cellSeparator = "·"

  /** The row label in an agent's cell label, `"<row> · <column>"`. */
  def cellRow(v: String): String =
    val at = v.lastIndexOf(s" ${cellSeparator} ")
    if at < 0 then
      v
    else
      v.substring(0, at)

  /** The column header in an agent's cell label, or "" without one. */
  def cellColumn(v: String): String =
    val at = v.lastIndexOf(s" ${cellSeparator} ")
    if at < 0 then
      ""
    else
      v.substring(at + cellSeparator.length + 2)

  /**
    * The row label and the position (from 0) in an agent's `move` value, `"<label> to <n>"` with
    * `n` from 1, or `first` or `last`.
    */
  def parseMove(v: String, size: Int): (String, Int) =
    val at = v.lastIndexOf(" to ")
    if at < 0 then
      throw AgentInputError(s"Write '<row label> to <position>', not '${v}'")
    val position = v.substring(at + 4).trim
    val to       =
      position.toLowerCase match
        case "first" =>
          0
        case "last" =>
          size - 1
        case n =>
          n.toIntOption
            .filter(p => p >= 1 && p <= size)
            .map(_ - 1)
            .getOrElse(throw AgentInputError(s"Position must be 1 to ${size}, first, or last"))
    (v.substring(0, at), to)

end ListCore

/** Whether a list selects one row, a set of rows, or (in a grid) one cell. */
private[ui] enum ListSelection[K]:
  case Single(selected: RxVar[Option[K]])
  case Multi(selected: RxVar[Set[K]])

  /** Nothing: a click or Enter only activates a row, as a read-only grid of results does. */
  case Off()

  /**
    * Cells of a grid: `column` gives the id of the active column, and `columns` pairs each column
    * id with its header, which names the cell for agents.
    */
  case Cell(
      selected: CellSelection[K],
      column: () => Option[String],
      columns: Seq[(String, String)]
  )
