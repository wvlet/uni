---
description: uni-ui collections for Scala.js, with virtualized VirtualList, Tree, and DataTable, keyboard navigation, multi-select, drag or keyboard reordering, and a fuzzy-search CommandPalette.
---

# Collections

Lists, trees, and tables render only the rows in view. Every row has the same height in pixels,
unless `.withRowHeights` gives each row its own or `.withMeasuredRowHeights()` measures them. The component scrolls inside its own box. Give it
a height, or put it in a flex column that bounds it. Add styles with `+=` so the component keeps
its own `style`.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import wvlet.uni.ui.base.Reorder
import scala.language.implicitConversions

case class FileNode(path: String, name: String, children: Seq[FileNode] = Seq.empty)
case class Call(id: Long, method: String, millis: Double)

val roots    = Seq(FileNode("src", "src", Seq(FileNode("src/main", "main"))))
val calls    = Rx.variable(Seq(Call(1, "getUser", 3.2)))
val expanded = Rx.variable(Set("src"))
val sort     = Rx.variable(Option(SortBy("millis", SortDirection.Descending)))

div(
  VirtualList(log.lines, rowHeight = 24, key = _.id, render = line => span(line.text))
    .withLabel("Log")(styleAttr += "height: 320px"),
  Tree(Rx.const(roots), children = _.children, key = _.path, render = f => span(f.name))
    .withLabel("Files")
    .withExpanded(expanded)
    .onSelect(f => openFile(f)),
  DataTable(
    calls,
    key = _.id,
    columns = Seq(
      Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method),
      Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f ms")).sortBy(_.millis).alignEnd
    )
  ).withLabel("RPC calls")
    .withSort(sort)
)
```

The live table below shows its source in the **Code** tab:

<UiGallery story="data-table/basic" embed height="440px" />

| Component | What it does |
|-----------|--------------|
| `VirtualList(items, rowHeight = 24, key = a => k, render = a => node)` | A long list with `role="listbox"`. `.withSelected(rxVar)` or `.withMultiSelect(setVar)`, `.onSelect`, `.withTypeahead(label)`, `.withOverscan(n)`, `.withReorder(itemsVar)`. `.withRowLabel(a => text)` names rows for `UiAgent`, and `.withAgentConfirm(a => Option(msg))` asks the human before an agent selects or drops a guarded row |
| `Tree(roots, children = a => Seq(...), key = a => k, render = a => node)` | An expandable tree with `role="tree"` over your own data. `.withExpanded(rxVar)` holds the open keys. It also takes `.withSelected` or `.withMultiSelect(setVar)`, `.onSelect`, `.withTypeahead`, `.withRowHeight`, `.withRowLabel`, and `.withAgentConfirm` |
| `DataTable(rows, key = a => k, columns = Seq(...))` | A table with `role="grid"` and a sticky header. A `Column(id, header, cell = a => node)` takes `.sortBy(f)`, `.withWidth("120px")`, `.alignEnd`, and `.withSubtitle(text)`. `.withSort(rxVar)` holds the `SortBy`. The table also takes `.withSelected`, `.withMultiSelect`, `.withSelectedCell`, `.withSelectedCells`, `.noSelection()`, `.withCenteredHeaders()`, `.withPreviewRows(n)`, `.withAutoHeight(maxRows)`, `.withGridStyle()`, `.withReorder(rowsVar)`, `.withRowLabel`, and `.withAgentConfirm` |
| `CommandPalette(open, commands)` | A ⌘K search box over `Command`s in a dialog near the top of the window. Typing filters by fuzzy match. `Command(id, label)` takes `.withGroup`, `.withHint`, `.withShortcut`, `.withKeywords`, and `.onRun` |

- **Keys.** Each row is keyed, as with `each`, so a row keeps its DOM node while it stays in view.
  Only changed rows render again.
- **Row heights.** `.withRowHeights(row => pixels)` on a list, tree, or table gives rows different
  heights, such as a log entry of several lines. The function computes the height from the row. It
  runs for every row when the rows change.

<UiGallery story="virtual-list/heights" embed height="330px" />

- **Measured rows.** `.withMeasuredRowHeights()` on a list, tree, or table wraps long text and makes
  each row as tall as its content. The row height (`rowHeight` or `.withRowHeight`) is then the least
  height of a row, and the estimate for rows that the user hasn't reached yet. For a better estimate,
  add `.withRowHeights`. The scrollbar can shift a little as estimates give way to real heights, but
  the rows in view stay in place, also when a row changes its height later. Prefer fixed heights, or
  `.withRowHeights`, when the app knows them.

```scala
VirtualList(log.lines, rowHeight = 28, key = _.id, render = line => span(line.text))
  .withMeasuredRowHeights()(styleAttr += "height: 320px")
```

<UiGallery story="virtual-list/measured" embed height="370px" />

<UiGallery story="data-table/measured" embed height="390px" />

- **Keyboard.** A list, tree, or table is one tab stop. The arrow keys, Home, End, PageUp, and
  PageDown move the highlighted row, and Enter or a click selects it. In a tree, Right opens a row
  and Left closes it. A table moves by cell, as in the WAI-ARIA grid pattern, and Enter or Space
  on a sortable header sorts the column.
- **Widgets in cells.** Enter or F2 on a cell that holds a button, link, or field moves focus into
  it. Escape or F2 moves focus back to the cell.
- **Cell selection.** `.withSelectedCell(cellVar)` on a table, with an
  `RxVar[Option[CellKey[K]]]`, selects one cell instead of a row. `onChange` sees the key
  `selectedCell`. `.withSelectedCells(rangeVar)`, with an `RxVar[Option[CellRange[K]]]`, selects a
  rectangle of cells. Shift with a click, an arrow key, Home, End, PageUp, or PageDown extends it,
  Ctrl+A selects every cell, and Escape clears. The `CellRange` has the row keys, in the order they
  were shown, and the column ids. `onChange` sees the key `selectedCells`.

<UiGallery story="data-table/cells" embed height="260px" />

- **Read-only results.** For a grid of query results, `.withSubtitle("bigint")` on a `Column`
  adds a second header line, such as the column type. `.noSelection()` makes a click, Enter, or
  Space select nothing, and `onSelect` still runs. `.withCenteredHeaders()` centers each header.
  Wrap a wide table in `ScrollArea(table)` for a sideways scrollbar that shows only on hover.
  `.withPreviewRows(10)` shows the first 10 rows and a "+N more rows" footer that shows the rest.
  `.withAutoHeight(maxRows = 30)` makes the box as tall as its rows, up to 30 rows.
  `.withGridStyle()` draws lines between the cells, shades the header, and makes each column as wide
  as its content, up to 400px. A column with `.withWidth` keeps its width.

<UiGallery story="data-table/grid" embed height="300px" />

<UiGallery story="data-table/results" embed height="420px" />

- **Multi-select.** `.withMultiSelect(setVar)` on a list, tree, or table lets the user select several
  rows. Shift+click selects a range, and Ctrl+click or ⌘+click adds or removes a row. Shift with an
  arrow key extends the range, Space toggles the highlighted row, Ctrl+A selects all, and Escape
  clears. `onChange` reports each change with the key `selected` and a `Set` value. In a tree,
  closing a row deselects the rows it hides.
- **Reordering.** `.withReorder(itemsVar)` on a list or table lets the user move rows, as
  [`Reorder`](./behaviors#reorder) does. Drag a row, or press Alt+ArrowUp, Alt+ArrowDown, Alt+Home,
  or Alt+End. `onChange` sees each move with the key `order`. With `.withMultiSelect`, the
  selected rows move as one block. On a touch screen, a long press drags a row; put
  `Reorder.grip` in it to drag at once. A table
  can't be reordered while a column sort is applied. An AI agent can move a row with the `move`
  action. See [Agents](./agents).
- **State.** Selection, open tree rows, the sort, and the order are `RxVar` values that you pass in.
  The app can set them or save them, for example with `Storage.local`.
- **The palette.** While the query is empty, the palette lists commands in order under their
  groups. When the user types, the best matches come first. uni-ui doesn't bind ⌘K, so bind it
  yourself:

```scala
val paletteOpen = Rx.variable(false)
Keyboard.bindAll("meta+k" -> (() => paletteOpen := true), "ctrl+k" -> (() => paletteOpen := true))

CommandPalette(
  paletteOpen,
  store.conversations.map { cs =>
    Seq(Command("new-chat", "New chat").withGroup("Chat").onRun(() => store.newChat())) ++
      cs.map(c => Command(s"chat-${c.id}", c.title).withGroup("Conversations").onRun(() => store.select(c.id)))
  }
)
```

To build your own collection, use the DOM-free logic in `wvlet.uni.ui.base`: `Windowing`,
`ListNavigation`, `TreeModel`, and `Fuzzy`.

A reorderable task list, where the selected tasks move together:

```scala
case class Task(id: Int, title: String)

val tasks  = Rx.variable(Seq(Task(1, "Write"), Task(2, "Review"), Task(3, "Ship")))
val picked = Rx.variable(Set.empty[Int])

VirtualList(tasks, rowHeight = 32, key = _.id, render = t => div(Reorder.grip, span(t.title)))
  .withLabel("Tasks")
  .withTypeahead(_.title)
  .withMultiSelect(picked)
  .withReorder(tasks)
  .onChange(d => if d.key == "order" && d.source == ChangeSource.Agent then d.cancel())
```

Drag a row, or select one and press Alt+ArrowUp:

<UiGallery story="virtual-list/reorder" embed height="380px" />

