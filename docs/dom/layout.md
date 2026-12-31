---
description: "Lay out a Scala.js app with uni-ui: stacks, responsive grids, and separators, resizable foldable side panes, splitters, a status bar, and a Dock of tab groups and splits that the user rearranges and the app saves as JSON."
---

# Layout and dock

uni-ui arranges content with stacks and grids, side panes that fold and resize, a status bar, and
a `Dock` of panels that the user rearranges.

## Stack, Grid, and Separator

`Stack` lays out children in a column or a row with a gap. `Grid` lays them out in equal columns,
or in as many columns of a minimum width as fit, so tiles reflow on a narrow screen:

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.ui.*
import scala.language.implicitConversions

val header = Stack.row(h2("Projects"), Badge("12"), Button("New").primary)
  .withGap(12)
  .withJustify(Justify.Between)

val cards = Grid(Seq("Docs", "API", "Billing", "Members").map(t => div(cls -> "card", t))*)
  .withMinColumnWidth(220)
  .withGap(16)

Stack(header, Separator(), cards).withGap(16)
```

| Component | What it does |
|-----------|--------------|
| `Stack(content*)`, `Stack.row(content*)` | A flex column (stretched) or row (centered across), 8px apart. `.withGap(px)`, `.withAlign(Alignment.Center)`, `.withJustify(Justify.Between)`, `.withWrap(true)`, `.row` and `.column` |
| `Grid(content*)` | A CSS grid of columns at least 200px wide, 12px apart. `.withColumns(n)` for exactly `n` columns, `.withMinColumnWidth(px)`, `.withGap(px)`, `.withRowGap(px)`, `.withAlign(a)` |
| `GridItem(content*)` | A grid child that spans: `.withColumnSpan(n)` (`0` takes the whole row) and `.withRowSpan(n)` |
| `ScrollArea(content)` | Sideways scrolling with a thin scrollbar that shows only on hover and takes no room below the content. `.withVerticalScroll()` adds one for up and down; give the area a `height` or `max-height` |
| `Separator()` | A 1px line with `role="separator"`. `.vertical` for a row, `.decorative` to hide it from assistive technology |

They render `div.uni-stack`, `div.uni-grid`, `div.uni-grid-item`, and `div.uni-separator`. The
components set the gap and the columns as inline `--uni-stack-gap`, `--uni-grid-columns`,
`--uni-grid-gap`, and `--uni-grid-row-gap` variables, so a CSS rule that changes one of them needs
`!important`.

## Panes and splitters

| Component | What it does |
|-----------|--------------|
| `FoldablePane(open, width = w, edge = e, content = element).withSplitter(splitter)` | A side pane that folds to zero width. Its content never reflows |
| `Splitter(size, range, edge, label)` | A resize grip. Drag it, or press the arrow keys. Double-click or Enter resets the size. Escape during a drag restores the size |
| `StatusBar(content*)` | A bar along the bottom. `StatusBar.spacer` pushes the rest to the end |

A resizable sidebar:

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions

val open  = Rx.variable(true)
val width = Rx.variable(272)
val range = SizeRange(min = 208, default = 272, max = 480)

FoldablePane(open, width = width, edge = Edge.Right, content = ChatList())
  .withSplitter(Splitter(width, range, Edge.Right, "Resize sidebar"))
```

The live sidebar below shows its source in the **Code** tab:

<UiGallery story="foldable-pane/basic" embed height="400px" />

`Edge` names the pane's inner side, which faces the main content. Use `Edge.Right` for a left
sidebar and `Edge.Left` for a right-hand dock.

## Dock

A `Dock` shows panels in tab groups and splits that the user rearranges, like the side panels of an
editor. Its arrangement is a `DockLayout`, plain data in an `RxVar` that you own. To save it as
JSON, use `Storage.local`:

```scala
val layout = Storage.local(
  "app.dock",
  DockLayout(DockNode.column(DockNode.group("details", "activity"), DockNode.group("terminal")))
)

Dock(
  layout,
  label = "Dock",
  panels = Seq(
    DockPanel("details", title = "Details", content = DetailsView()),
    DockPanel("activity", title = "Activity", content = ActivityLog())
      .withTab(Icons.activity, "Activity", Badge(count)),
    DockPanel("terminal", title = "Terminal", content = ShellView()).withClosable(false)
  )
).withActions(IconButton("Close dock", Icons.panelRight).onClick(() => dockOpen := false))
```

Drag a tab onto another group or onto an edge:

<UiGallery story="dock/basic" embed height="460px" />

- **Layout.** A layout is a tree of `DockNode.Split(direction, children, sizes)` and
  `DockNode.Group(panels, active)`. Build one with `DockNode.row`, `DockNode.column`, and
  `DockNode.group`. `sizes` are shares of the space that sum to 1. The layout names panels by id
  only.
- **Rearranging.** Drag a tab onto another group's tabs to move it there, onto the middle of a
  group to add it, or onto an edge of a group to split the group. Escape cancels the drag. A group
  that loses its last tab disappears.
- **Floating groups.** **Float** in a tab's menu moves the panel into a group over the grid. The
  layout saves it in `floating` as a `DockFloat(panels, active, box)`. **Dock** in the menu puts the
  panel back into the grid.
- **Detached windows.** With `.withDetach(true)`, **Open in new window** moves a panel into a
  browser window of its own. From code, call `dock.detach(id)` and `dock.reattach(id)`. A detached
  window is not saved, so after a reload the panel is back in its tab. The panel's dialogs, menus,
  and portals open in its window, and global `Keyboard.bind` shortcuts work there too. When a
  shortcut opens a dialog or command palette of the page, the page's window comes to the front.
  Closing it brings the detached window back, except after Escape with nothing typed or clicked,
  when browsers don't allow it. A detached window
  follows the stylesheets in the page's `<head>`, including those added or changed later,
  but not rules added with `insertRule`. In an Electron app, allow `about:blank` in `setWindowOpenHandler`.
- **Maximize.** The button at the end of a group's tab bar makes that group fill the dock. From
  code, call `dock.maximize(id)` and `dock.restore()`. The layout saves the state in `maximized`.
- **Keyboard.** In a tab bar, the arrow keys, Home, and End switch tabs. With Alt, the same keys
  move the focused tab within its group, as [`Reorder`](./behaviors#reorder) does in a list.
  Delete closes a closable tab. A tab's context menu moves, splits, and closes the tab. The border
  between two children is a separator. Drag it, or move it with the arrow keys. `.withMinPanelSize(px)`
  sets the smallest child size.
- **Panels.** The Dock creates a panel's content the first time it shows and keeps it, so a moved
  panel keeps its state. `dock.open(id)` shows a panel, and `dock.hidden` lists the closed ones. A
  panel with `.withClosable(false)` can't be closed.
- **Focus from code.** `dock.focusGroup(i)` focuses the active tab of group `i`, counted from 0 in
  reading order. `dock.focusPanel(id)` shows a panel and focuses its tab. The Dock binds no keys,
  so pick your own shortcuts:
  `(1 to 9).foreach(n => Keyboard.bind(s"ctrl+${n}", () => dock.focusGroup(n - 1)))`.
- **Saved layouts.** The Dock drops panel ids it doesn't know, so removing a panel never breaks a
  saved layout. A save that it can't read falls back to your default.
- **Changing it from code.** `DockModel` in `wvlet.uni.ui.base` has the Dock's operations, such as
  `move`, `split`, `close`, and `float`, as pure functions on a `DockLayout`. Use them to set a
  layout from a command, or to test a layout without a DOM. `layout.open(id)` and
  `layout.close(id)` are shortcuts.
