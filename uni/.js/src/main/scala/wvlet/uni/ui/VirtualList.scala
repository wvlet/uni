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

import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Rx, RxVar}

import scala.language.implicitConversions

/**
  * A long list that renders only the rows in view, so ten thousand rows scroll like ten. Every row
  * is `rowHeight` pixels tall, and the list scrolls inside its own box: give it a height (or a flex
  * parent that bounds it), or it grows to fit every row.
  *
  * {{{
  *   VirtualList(log.lines, rowHeight = 24, key = _.id, render = line => span(line.text))
  *     .withLabel("Log")
  *     .onSelect(line => open(line))
  * }}}
  *
  * The list takes focus as one tab stop (`role="listbox"`); the arrow keys, Home, End, PageUp,
  * PageDown, and typing a letter (with [[withTypeahead]]) move the highlighted row, Enter or a
  * click selects it. Rows are keyed by `key`, so a row keeps its DOM node while it stays in view.
  * The container is `div.uni-list.uni-virtual-list`; rows are `div.uni-list__row` with
  * `role="option"`, `aria-selected`, and `data-active="true"` on the highlighted one.
  */
class VirtualList[A, K] private (
    items: Rx[Seq[A]],
    rowHeight: Int,
    key: A => K,
    renderRow: A => DomNode,
    label: Option[String],
    selected: RxVar[Option[K]],
    onSelectFn: A => Unit,
    overscan: Int,
    typeahead: Option[A => String],
    changeHandler: ChangeHandler,
    multiSelected: Option[RxVar[Set[K]]],
    reorderable: Option[RxVar[Seq[A]]],
    rowLabel: Option[A => String],
    agentConfirm: Option[A => Option[String]],
    rowHeights: Option[A => Int],
    measureRows: Boolean
) extends RxElement:

  private def copy(
      label: Option[String] = label,
      selected: RxVar[Option[K]] = selected,
      onSelectFn: A => Unit = onSelectFn,
      overscan: Int = overscan,
      typeahead: Option[A => String] = typeahead,
      changeHandler: ChangeHandler = changeHandler,
      multiSelected: Option[RxVar[Set[K]]] = multiSelected,
      reorderable: Option[RxVar[Seq[A]]] = reorderable,
      rowLabel: Option[A => String] = rowLabel,
      agentConfirm: Option[A => Option[String]] = agentConfirm,
      rowHeights: Option[A => Int] = rowHeights,
      measureRows: Boolean = measureRows
  ): VirtualList[A, K] =
    new VirtualList(
      items,
      rowHeight,
      key,
      renderRow,
      label,
      selected,
      onSelectFn,
      overscan,
      typeahead,
      changeHandler,
      multiSelected,
      reorderable,
      rowLabel,
      agentConfirm,
      rowHeights,
      measureRows
    )

  /** The accessible name of the list. */
  def withLabel(l: String): VirtualList[A, K] = copy(label = Some(l))
  def noLabel(): VirtualList[A, K]            = copy(label = None)

  /** The key of the selected row, set by Enter or a click; the app can also set it. */
  def withSelected(s: RxVar[Option[K]]): VirtualList[A, K] = copy(selected = s)

  /**
    * Lets the user select several rows, whose keys live in `s`: Shift or Ctrl (⌘) with a click,
    * Shift with an arrow key, Space, Ctrl+A, and Escape change the set, as in a file list. The list
    * then leaves [[withSelected]]'s variable alone.
    */
  def withMultiSelect(s: RxVar[Set[K]]): VirtualList[A, K] = copy(multiSelected = Some(s))

  /** Selects one row at a time, in [[withSelected]]'s variable (the default). */
  def noMultiSelect(): VirtualList[A, K] = copy(multiSelected = None)

  /**
    * Lets the user reorder the rows by dragging one, or with Alt+ArrowUp, Alt+ArrowDown, Alt+Home,
    * and Alt+End on the highlighted row, as [[base.Reorder]] does. The new order is written to
    * `order`, the variable the list shows, after [[onChange]] sees it under the key `order`. With
    * [[withMultiSelect]], a selected row moves the whole selection as one block.
    *
    * {{{
    *   VirtualList(tasks, rowHeight = 32, key = _.id, render = t => span(t.title)).withReorder(tasks)
    * }}}
    */
  def withReorder(order: RxVar[Seq[A]]): VirtualList[A, K] = copy(reorderable = Some(order))
  def noReorder(): VirtualList[A, K]                       = copy(reorderable = None)

  /** Runs when Enter or a click selects a row; [[ChangeCause.current]] tells which. */
  def onSelect(f: A => Unit): VirtualList[A, K] = copy(onSelectFn = f)

  /**
    * Called before Enter or a click changes the selection, or before a move changes the order;
    * `cancel()` keeps it. Keys: `selected` and `order`.
    */
  def onChange(f: ChangeHandler): VirtualList[A, K] = copy(changeHandler = f)

  /**
    * The height of each row in pixels, for rows of different heights, such as a log line that may
    * hold several lines of text. The list computes `f` for every row when its rows change, so `f`
    * should be quick and depend only on the row. Without it, every row has the same height.
    *
    * {{{
    *   .withRowHeights(line => 8 + 16 * line.text.linesIterator.size)
    * }}}
    */
  def withRowHeights(f: A => Int): VirtualList[A, K] = copy(rowHeights = Some(f))
  def noRowHeights(): VirtualList[A, K]              = copy(rowHeights = None)

  /**
    * Makes each row as tall as its content, so that long text wraps, and at least `rowHeight`
    * pixels. Only rows near the view are measured. The others count with `rowHeight`, or with
    * [[withRowHeights]] when it is set, until the user scrolls to them, so the scrollbar can shift
    * a little; the rows in view stay in place. A row follows later changes of its height, such as
    * an edit or a new width.
    *
    * {{{
    *   .withMeasuredRowHeights()
    * }}}
    */
  def withMeasuredRowHeights(): VirtualList[A, K] = copy(measureRows = true)

  /** Gives rows the height that `rowHeight` or [[withRowHeights]] sets (the default). */
  def noMeasuredRowHeights(): VirtualList[A, K] = copy(measureRows = false)

  /** How many rows to render beyond each edge of the view (8 by default). */
  def withOverscan(n: Int): VirtualList[A, K] = copy(overscan = math.max(0, n))

  /** Typing a letter moves to the next row whose label starts with it. */
  def withTypeahead(label: A => String): VirtualList[A, K] = copy(typeahead = Some(label))
  def noTypeahead(): VirtualList[A, K]                     = copy(typeahead = None)

  /**
    * The text that names a row for [[agent.UiAgent]] (snapshot items, the `select` action, and the
    * change feed) and in reorder announcements. Without it, a row is named by its [[withTypeahead]]
    * text, then by its key's `toString`. It doesn't turn on typeahead.
    */
  def withRowLabel(f: A => String): VirtualList[A, K] = copy(rowLabel = Some(f))
  def noRowLabel(): VirtualList[A, K]                 = copy(rowLabel = None)

  /**
    * Rows an agent may select or drop from the selection only after the human allows it: `f` gives
    * the question for a guarded row, or None. It works for rows scrolled out of view too, since it
    * reads the data rather than the rendered row.
    *
    * {{{
    *   .withAgentConfirm(u => Option.when(u.role == "admin")(s"Change the selection of \${u.name}?"))
    * }}}
    */
  def withAgentConfirm(f: A => Option[String]): VirtualList[A, K] = copy(agentConfirm = Some(f))
  def noAgentConfirm(): VirtualList[A, K]                         = copy(agentConfirm = None)

  override def render: RxElement = ListCore[A, K](
    items,
    key,
    rowHeight,
    overscan,
    containerClass = "uni-virtual-list",
    containerAttrs = Seq(role -> "listbox", label.map(ariaLabel -> _).getOrElse(DomNode.empty)),
    containerStyle = "",
    spacerAttrs = Seq(role -> "presentation"),
    rowRole = "option",
    rowAttrs =
      (_, i, count) =>
        Seq(ariaPosinset -> i.map(n => (n + 1).toString), ariaSetsize -> count.map(_.toString)),
    renderRow = renderRow,
    selection = multiSelected.fold(ListSelection.Single(selected))(ListSelection.Multi(_)),
    onSelect = onSelectFn,
    typeaheadLabel = typeahead,
    extraKey = (_, _, _) => false,
    header = DomNode.empty,
    changeHandler = changeHandler,
    slot = "virtual-list",
    reorderable = reorderable,
    itemLabel = rowLabel,
    agentConfirm = agentConfirm,
    rowHeightOf = rowHeights,
    measureRows = measureRows
  )

  end render

end VirtualList

object VirtualList:
  // `new` is required in this file: the `apply` below replaces the constructor proxy
  private[ui] val defaultOverscan = 8

  def apply[A, K](
      items: Rx[Seq[A]],
      rowHeight: Int,
      key: A => K,
      render: A => DomNode
  ): VirtualList[A, K] =
    new VirtualList(
      items,
      rowHeight,
      key,
      render,
      label = None,
      selected = Rx.variable(None),
      onSelectFn = _ => (),
      overscan = defaultOverscan,
      typeahead = None,
      changeHandler = ChangeGate.noHandler,
      multiSelected = None,
      reorderable = None,
      rowLabel = None,
      agentConfirm = None,
      rowHeights = None,
      measureRows = false
    )
