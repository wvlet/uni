# Browser UI: uni-dom and uni-ui (Scala.js)

`wvlet.uni.dom` (in `uni`) renders `RxElement` components into the DOM. It has no virtual DOM: an
`Rx` value embedded in the markup updates its own part of the DOM in place. `wvlet.uni.ui` (uni-ui,
also in `uni`) adds ready-made components styled by `uni-ui.css`. Both are Scala.js only. They
work in a browser and in an Electron renderer (see [electron.md](electron.md)).

## Setup

```scala sbt
// build.sbt (Scala.js project)
libraryDependencies += "org.wvlet.uni" %% "uni" % "<version>"  // replaces the former uni-ui artifact

// project/plugins.sbt: copies uni-ui.css out of the jar on every compile
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "<version>")
lazy val app = project
  .enablePlugins(ScalaJSPlugin, UniPlugin)
  .settings(uniUiCssFile := baseDirectory.value / "web" / "uni-ui.css")
```

Then `@import './uni-ui.css';` once from the app stylesheet. Every rule is in `@layer uni`, so
unlayered app CSS wins. With Tailwind v4, declare
`@layer theme, base, uni, components, utilities;` before the imports so utilities override uni-ui.

## Components with uni-dom

A component is a class that extends `RxElement` and implements `render`. State lives in `Rx`
variables. Embedding an `Rx` in markup or an attribute keeps that spot up to date.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import scala.language.implicitConversions

case class Todo(id: Int, title: String, done: Boolean)

class TodoApp extends RxElement:
  private val todos = Rx.variable(Seq.empty[Todo])
  private val draft = Rx.variable("")

  private def add(): Unit =
    val title = draft.get.trim
    if title.nonEmpty then
      todos := todos.get :+ Todo(todos.get.size, title, done = false)
      draft := ""

  override def render: RxElement = div(
    cls -> "todo-app",
    input(value.bind(draft), placeholder -> "What needs doing?"), // two-way binding
    button(onclick -> { () => add() }, disabled -> draft.map(_.isBlank), "Add"),
    // `each` keys rows, so unchanged rows keep their DOM nodes
    ul(todos.each(_.id)(t => li(t.title))),
    span(todos.map(ts => s"${ts.count(!_.done)} left"))
  )

def main(): Unit = TodoApp().renderTo("app") // mounts into <div id="app">
```

- Events are lowercase DOM names: `onclick -> { () => ... }`, `oninput -> { (e: dom.Event) => ... }`.
- Attributes are `name -> value`, and `cls += "x"` appends. Use `styleAttr`, `titleAttr`, `tpe` and
  `forId` for `style`, `title`, `type` and `for`. `data("k") -> v` sets `data-k`.
- Boolean attributes (`disabled`, `hidden`, ...) take a `Boolean` or an `Rx[Boolean]`. `false`
  removes the attribute.
- `rx.each(key)(render)` renders a keyed list. `rx.eachRx(key)((first, current) => ...)` updates a
  row in place through `current: Rx[A]`.
- Helpers in `wvlet.uni.dom` include `Keyboard.bind("meta+k", f)`, `Storage.local(key, default)`
  (an `RxVar` that persists), `Router`, `Portal`, `MediaQuery`, `ClickOutside` and `Focus`.

## uni-ui components

uni-ui components are immutable `RxElement`s. Builder methods return a copy (but `onChange` on
`TabList` and `Splitter` sets the handler in place), options are `withXXX`, and callbacks are `onXXX`. They read `Rx` values and write to the `RxVar`s you pass in.
Apply extra attributes with a second call: `Button("Save")(cls += "w-full", data("testid") -> "save")`.

```scala
import wvlet.uni.ui.*
import wvlet.uni.ui.base.{Align, Side}

def send(text: String): Unit   = ()
def deleteSession(): Unit      = ()
val closeIcon: RxElement       = span("×")

val message    = Rx.variable("")
val busy       = Rx.variable(false)
val view       = Rx.variable("chat")
val menuOpen   = Rx.variable(false)
val confirmDel = Rx.variable(false)
val region     = Rx.variable("tokyo")
val toaster    = Toaster()

val composer = div(
  Textarea(message).withRows(4).withPlaceholder("Write a message"),
  Button("Send").primary.withDisabled(busy).onClick(() => send(message.get)),
  IconButton("Close", closeIcon).onClick(() => busy := false),
  TabList(view, label = "Views", tabs = Seq(Tab("chat", "Chat"), Tab("logs", "Logs"))),
  Select(region, options = Seq("tokyo", "oregon"), optionLabel = r => r.capitalize).withLabel("Region"),
  Tooltip(
    "More actions",
    trigger = Menu(
      menuOpen,
      trigger = IconButton("More", closeIcon),
      entries = Seq(MenuItem("Delete").onSelect(() => confirmDel := true))
    ).withAlign(Align.End)
  ).withSide(Side.Left),
  AlertDialog(confirmDel, title = "Delete this session?")
    .withConfirmLabel("Delete")
    .danger
    .onConfirm(() => deleteSession()),
  toaster
)
```

Every component takes one parameter list of the arguments it cannot work without. Name the
functions, triggers, and multi-value arguments (`key = _.id`, `render = ...`, `trigger = ...`), and
pass several values as a `Seq` (`entries = Seq(...)`). `content` takes one element or a `Seq`
(`content = form`, `content = Seq(title, form)`). Options are `withXXX`
methods.

| Group | Components |
|-------|------------|
| Controls | `Button` (`.primary`, `.ghost`, `.danger`, `.small`), `IconButton(label, icon)`, `Input(rxVar)`, `Textarea(rxVar)`, `Select(rxVar, options = Seq(...), optionLabel = a => text)` |
| Forms | `Field("Email", Input(rxVar)).withDescription(hint).withError(rxOptionString)` (visible label, hint, and error, connected to one control), `Checkbox(boolVar, label = "...")` (`.withMixed(rx)`), `Switch(boolVar, label = "...")`, `RadioGroup(rxVar, options = Seq(...), optionLabel = a => text)` (`.horizontal`), `Slider(doubleVar)` (`.withRange(min, max)`, `.withStep(s)`, `.withValueText(f)`), `NumberInput(doubleVar)` (exact number with buttons: `.withRange(min, max)`, `.withMin(m)`, `.withStep(s)`, `.withDecimals(n)`, `.withUnit("GB")`; `NumberInput.optional(optionDoubleVar)` may be empty), `Combobox(optionVar, options = Seq(...), optionLabel = a => text)` (searchable long list, bound to an `RxVar[Option[A]]`), `Combobox.search(optionVar, optionLabel = f)(text => rx)` (options from a server as `Rx[Seq[A]]`) |
| Navigation and layout | `Stack(content*)` / `Stack.row(content*)` (`.withGap(px)`, `.withAlign(Alignment.Center)`, `.withJustify(Justify.Between)`, `.withWrap(true)`), `Grid(content*)` (`.withColumns(n)` or `.withMinColumnWidth(px)` for responsive columns, `.withGap(px)`) with `GridItem(content*).withColumnSpan(n)`, `Separator()` (`.vertical`, `.decorative`), `TabList(rxVar, label = "...", tabs = Seq(Tab(value, content*)))`, `TabPanel(tabs, render = a => element)`, `FoldablePane(open, width = w, edge = e, content = element).withSplitter(splitter)`, `Splitter(size, range, edge, label)`, `Dock(layoutVar, label = "...", panels = Seq(DockPanel(id, title = "...", content = element)))` (groups float over the grid as `DockLayout(root, floating = Seq(DockFloat.of(DockBox(x, y, w, h), ids*)))`; `.withDetach(true)` lets people open a panel in its own window, as `dock.detach(id)` does; `dock.maximize(id)` / `dock.restore()` make a grid group fill the dock, saved as `DockLayout.maximized`) |
| Display | `Badge`, `Kbd`, `StatusBar` |
| Overlays | `Popover(open, trigger = element, content = element)`, `Tooltip(text, trigger = element)`, `Menu(open, trigger = element, entries = Seq(MenuItem(...), ...))`, `ContextMenu(target, entries = Seq(...))`, `Dialog(open, content = element)`, `AlertDialog(open, title = "...")`, `Toaster()` with `.info`/`.success`/`.error`. `.withInline(true)` renders a `Dialog`, `AlertDialog`, or `Popover` in place (a dialog blocks only its `position: relative` panel; CSS places an inline popover) |
| Collections (windowed, except `CommandPalette`; `.withRowHeights(row => px)` for rows of different heights, `.withMeasuredRowHeights()` for wrapped text) | `VirtualList(itemsRx, rowHeight = 24, key = a => k, render = a => node)`, `Tree(rootsRx, children = a => Seq(...), key = a => k, render = a => node)`, `DataTable(rowsRx, key = a => k, columns = Seq(Column(id, header, cell = a => node), ...))`, `CommandPalette(open, commandsRx)` (a dialog with the best 50 matches; `.withLimit(n)`) |
| Theme | `ColorScheme.bind(rxVar)` with `ColorScheme.System`/`Light`/`Dark` |

Overlays render at the end of `<body>` and share one behavior:
- Escape closes the top overlay only. A press outside closes every overlay above the pressed one, up
  to a dialog.
- Focus moves into a popover, menu, select, or dialog on open, and back to where it was on close (or
  onward, if that element is gone). A tooltip or toast doesn't take focus.
- Anchored overlays flip and shift to stay in the window, and follow a moving trigger.
- A dialog makes the rest of the page `inert` (except toasts), so pointers and `UiAgent` reach
  only the dialog; closing it closes the overlays opened inside it (`onChange` reason
  `parent-close`).
- To close one from code, set its `open := false`.

Collections are one tab stop. They track the highlighted row with `aria-activedescendant`. Lists,
trees, and tables render only the rows in view, so give them a bounded height (or, on a table,
`.withAutoHeight(maxRows)`).

```scala
case class Call(id: Long, method: String, millis: Double)

val calls       = Rx.variable(Seq(Call(1, "getUser", 3.2)))
val pickedIds   = Rx.variable(Set.empty[Long])
val paletteOpen = Rx.variable(false)

val table = DataTable(
  calls,
  key = _.id,
  columns = Seq(
    Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method),
    Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f ms")).sortBy(_.millis).alignEnd
  )
).withLabel("RPC calls")
  // Shift/Ctrl+click, Shift+Arrow, Space, Ctrl+A; withSelected(optionVar) for one row
  .withMultiSelect(pickedIds)
  // Up from the first row reaches the header (Enter sorts); Enter/F2 enter a widget in a cell,
  // Escape returns. .withSelectedCell(cellVar) selects one CellKey(row, column) instead of rows,
  // and .withSelectedCells(rangeVar) a rectangle (CellRange) that Shift+arrows or Shift+click extend.
  // For read-only results, .noSelection() selects nothing (onSelect still runs), and
  // Column(...).withSubtitle("bigint") shows a muted second header line, such as the type;
  // .withCenteredHeaders() centers the headers over their columns. ScrollArea(table) scrolls a
  // wide table sideways with a hover-only thumb and no scrollbar strip below the last row.
  // .withPreviewRows(10) shows the first rows and a "+N more rows" footer that shows the rest;
  // .withAutoHeight(maxRows = 30) sizes the box to header + rows + footer instead of a height;
  // .withGridStyle() draws cell lines, shades the header, and fits each column to its content
  // Drag a row or press Alt+ArrowUp/Down to move it; selected rows move together. The new order
  // goes to `calls` through onChange (key "order"); off while a column sort is applied. On touch,
  // a long press drags a row. With a Reorder.grip in the row (e.g. a Column cell = _ => Reorder.grip),
  // drags start only from the grip, without the long press
  .withReorder(calls)(styleAttr += "height: 320px")

val palette = CommandPalette(
  paletteOpen,
  Rx.const(Seq(Command("new-chat", "New chat").withGroup("Chat").onRun(() => send(""))))
)
// uni-ui binds no global keys; bind them in the app
Keyboard.bind("meta+k", () => paletteOpen := true)
```

## Watching and refusing changes

`onChange` on a component sees each change it is about to make to an `RxVar` you passed in
(`open`, `selected`, `selectedCell`, `selectedCells`, `checked`, `value`, `expanded`, `sort`,
`order`, `size`, `layout`). `d.cancel()`
keeps the old value. `d.source` is `Pointer`, `Keyboard`, `Programmatic`, or `Agent`. Inside `onClick`,
`onSelect`, and similar callbacks, `ChangeCause.current` gives the same reason and source.

```scala
val unsaved = Rx.variable(false)

val guardedTabs = TabList(view, label = "Views", tabs = Seq(Tab("chat", "Chat"), Tab("logs", "Logs")))
  .onChange(d => if unsaved.get then d.cancel())

val agentSafeRegion = Select(region, options = Seq("tokyo", "oregon"), optionLabel = s => s).onChange { d =>
  if d.source == ChangeSource.Agent then d.cancel()
}

// Changes that components make inside the block report ChangeSource.Agent
def agentClick(el: org.scalajs.dom.HTMLElement): Unit =
  ChangeSource.withSource(ChangeSource.Agent)(el.click())
```

Writes the app makes itself (`open := false`) are not reported.

## Letting an AI agent operate the UI

`UiAgent` (package `wvlet.uni.ui.agent`) exposes the components on screen to an agent: refs,
kinds, labels, values, items, and the actions they allow, each with a JSON Schema for its
value. Agent actions run as `ChangeSource.Agent` through `onChange`, which can cancel them.

```scala
import wvlet.uni.ui.agent.{AgentPolicy, UiAgent}

val deleteButton = Button("Delete").danger(UiAgent.confirm("Delete the project?"))
val tokenField   = Input(Rx.variable("")).withLabel("Token")(UiAgent.secret)

val agent = UiAgent.install(AgentPolicy.allowAll) // or AgentPolicy.readOnly
agent.snapshot()                                   // Seq[UiNode]
agent.act("select:region", "select", Some("oregon"))
agent.act("table:rpc-calls", "move", Some("1 to 3")) // a .withReorder list or table
// A table with .withSelectedCell: agent.act(ref, "selectCell", Some("<row label> · <column header>"))
agent.changes(since = 0)                           // people's changes since a cursor
agent.installWebMcp()                              // WebMCP tools where the browser has them
```

- `UiAgent.hidden` removes a subtree, `UiAgent.secret` redacts a value (password fields always
  are), `UiAgent.confirm(msg)` asks the human first, and `UiAgent.ref("name")` sets a stable ref.
- `.withAgentConfirm(r => Option(msg))` on `VirtualList`, `Tree`, or `DataTable` asks the human
  before an agent selects a guarded row or drops one from the selection. A field with
  `.withReadOnly(true)` lists no agent actions.
- A toast is a `toast` node with `dismiss`; an open `CommandPalette` is a `commandpalette` node
  whose `run` takes one command label. Agents can't press ⌘K, so give them an opener (a
  button that sets `open`). Unlabeled lists, tables, selects, and dialogs read as their kind.
- Agents see list, tree, and table rows by `.withRowLabel(r => text)` on `VirtualList`, `Tree`,
  or `DataTable`; otherwise by the `.withTypeahead` text (lists and trees), then the key's `toString`.
  `withRowLabel` doesn't turn on typeahead.
- A `Dock` is a `dock` node with its panels' components inside, including those of panels
  detached into their own windows. It offers `maximize`, `restore`, `move`, `split`, `float`,
  and `dock` when they apply.
- `agent.api` is `wvlet.uni.ui.agent.UiAgentApi` (JSON text; every method returns `Rx[String]`), so
  `MCPServer().withTools[UiAgentApi](agent.api)` serves it as MCP tools. In Electron, serve it to
  the main process with `ElectronRenderer.serve(RPCRouter.of[UiAgentApi](agent.api))` (see
  [electron.md](electron.md)).

`UiHistory` records those changes by source, so the app can revert what the agent did without
losing the human's edits, or stage the agent's suggestions to accept or revert together:

```scala
import wvlet.uni.ui.agent.UiHistory

val changeLog = UiHistory.record()
val stage     = changeLog.stage("Suggested values") // agent changes join it until accepted/reverted
stage.revert()                                       // or stage.accept(); Seq[UndoResult]
changeLog.undoSource(ChangeSource.Agent)             // newest first; `conflict` keeps later edits
changeLog.entries.map(_.describe)                    // "Agent set Region to oregon"
```

- Undo writes back through the current owner's `onChange` with `ChangeReason.Undo` (cancelable)
  and is not recorded as a new change. Dock layouts and splitter sizes are undoable; one drag is
  one entry, and a drag cancelled with Escape (which puts the size back) leaves none. Presses and app callbacks are not recorded; `open`, `expanded`, and secret values
  report `unsupported`; an unmounted component reports `missing`. A standalone `Reorder` is undone
  through its own `onChange`.

## Recording which components people use

`UiTelemetry` (package `wvlet.uni.ui.telemetry`) records presses, committed changes, dialog and
menu open/close, tab view time, and palette commands. Each event is named by the component's
kind and agent ref (`button:save`, or `UiAgent.ref("name")`), so the app needs no tracking calls:

```scala
import wvlet.uni.ui.telemetry.{UiTelemetry, UiTelemetryConfig, UiTelemetrySink}

val usage = UiTelemetryConfig(UiTelemetrySink.relay()) // posts to UiTelemetryRelay on the server
  .withSampleRatio(0.5)
  .install()
usage.uninstall()
```

- `UiTelemetrySink.relay()` posts to `/_uni/telemetry/ui`. The server adds
  `UiTelemetryRelay(telemetry)` (`wvlet.uni.http`), which accepts only `ui.*`/`command.*`
  events and sends them to OTLP `/v1/logs` with `withOtlp`. `UiTelemetrySink.datadogRum()`
  reports RUM custom actions instead.
- Values are off except tab labels (`withValueKinds("tabs", "select")` replaces the set of kinds). Secret and hidden
  components follow the `UiAgent` rules, and changes the app's own code makes are left out.
- Install after consent: nothing is recorded before `install` or after `uninstall()`.

## Behaviors for your own widgets

`wvlet.uni.ui.base` holds the interaction logic uni-ui is built from. Each behavior is a pure model
plus a binding modifier; ones that change an app `RxVar` take an `onChange` handler, like the
components. Full catalog: `docs/dom/behaviors.md`.

```scala
import wvlet.uni.ui.base.*

// A chat thread that follows new content unless the reader scrolled up
val stick = StickToBottom()
val chatLog = div(cls -> "thread", stick.binding)
stick.scrollToBottom()  // after the user sends a message

// A composer with terminal-style ArrowUp/ArrowDown history
val prompt  = Rx.variable("")
val history = InputHistory()
val promptBox = textarea(value.bind(prompt), history.keys(prompt), Keyboard.onEnter { () =>
  history.add(prompt.get)
  prompt := ""
})

// Multi-select in your own list (VirtualList, Tree, and DataTable have .withMultiSelect)
val picked    = Rx.variable(Set.empty[String])
val selection = Selection(picked)

// Reorder by drag, or Alt+ArrowUp/Down on a focused item; each move is announced.
// withSelection (the same Set var as Selection) moves the selected items together;
// drags near the edge of the list's scroll container autoscroll
val tasks   = Rx.variable(Seq("Write", "Review", "Ship"))
val reorder = Reorder(tasks).withSelection(picked)
// Reorder.grip: a grip icon that starts drags, including touch (a swipe elsewhere scrolls);
// Reorder.handle marks your own element as the grip
val taskList = ul(tasks.each(identity)(t => li(tabindex -> "0", reorder.item(t), Reorder.grip, t)))
// When the RxVar holds items rather than keys: Reorder.by(items, label = _.title)(_.id)

Announce.prepare()                    // once at startup, so the first message is read
Announce.polite("Response complete")  // screen readers only
```

- `Typeahead().onKey(e, labels, activeIndex)`: buffered search ("ca" finds "Cat"). When
  `typeahead.joinsSearch(e)`, send Space to `onKey` rather than selecting, so "new york" works.
- `FocusRecovery.within("li")` on a list keeps focus in it when the focused item is removed.
- `RovingFocus`, `ListNavigation`, `FocusTrap`/`FocusReturn`, `Dismiss`, `Anchored`, `Windowing`.
- Right-to-left (`dir="rtl"`): uni-ui widgets mirror ArrowLeft/ArrowRight on their own,
  except `Splitter`, whose keys follow its fixed side. For your
  own keys, `RovingFocus.nextIndex(e.key, i, n, rtl = TextDirection.mirrors(e))`, or
  `TextDirection.logicalKey(e.key, rtl)`.
- `OnMount(el => cancelable)` (uni-dom) binds your own behavior to any element.

## Styling

- Restyle with `--uni-*` variables set after `uni-ui.css`, not by changing Scala code:
  - colors: `--uni-canvas`, `--uni-surface`, `--uni-panel`, `--uni-raised`, `--uni-fg`,
    `--uni-muted`, `--uni-line`, `--uni-accent`, `--uni-danger`, `--uni-success`, and the text
    on a fill: `--uni-accent-fg`, `--uni-danger-fg`;
  - radii: `--uni-radius-sm`, `--uni-radius`, `--uni-radius-lg`;
  - fonts: `--uni-font-sans`, `--uni-font-mono`, `--uni-font-size`;
  - stacking: `--uni-z-popover`, `--uni-z-dialog`, `--uni-z-toast`.
- `data-code-theme="vivid"`, `"solarized"`, or `"quiet"` on `<html>` (or around the editors) sets
  every `--uni-code-*` color of CodeEditor and SyntaxHighlighter, in light and dark.
- `data-theme="light"` or `"dark"` on `<html>` forces a scheme. With no attribute, the OS setting
  decides.
- The root and the main parts have `data-slot`: the component name for its root (`button`, `menu`, `data-table`)
  and `<component>-<part>` inside (`menu-item`, `dialog-title`, `dock-tab`). Target those in CSS
  and tests. Classes follow `uni-<component>` and `uni-<component>--<variant>` (for example
  `uni-button--primary`). Overlays carry `data-state="open"`/`"closed"`, and anchored ones `data-side`. Style
  those instead of adding Scala code.
- Animations: a closing overlay keeps `data-state="closed"` until its CSS exit animation ends. With
  `animation: none` it unmounts at once.

## Testing

`uni-test` on Scala.js includes the DOM testing kit. Run it in headless Chromium with the
`sbt-uni-playwright` plugin (see [testing.md](testing.md#testing-a-uni-dom-ui-scala-js)).
`DomTestSupport` unmounts everything after each test. `Rx` updates re-render synchronously, so
assert right after `fireEvent`.

```scala
import wvlet.uni.dom.testing.*

class ComposerTest extends DomTestSupport:
  test("Send runs once per click") {
    var sent = 0
    val m    = mount(Button("Send").onClick(() => sent += 1))
    fireEvent.click(m.get("button"))
    sent shouldBe 1
  }

  test("Delete asks for confirmation") {
    val open = Rx.variable(false)
    mount(AlertDialog(open, title = "Delete?").withConfirmLabel("Delete"))
    open := true
    org.scalajs.dom.document.querySelector("[role=alertdialog]") shouldNotBe null
  }
```

`checkPattern(root, pattern)` checks a widget against its WAI-ARIA APG pattern: roles, required
states, an accessible name, id references that resolve, one focus model, and then the keys the
pattern requires. It returns `Rx[Seq[AriaViolation]]`; settle first when an overlay opened, and
call it last, since the keys change state (`keyboard = false` skips them). Patterns: `Tabs`,
`Menu`, `MenuButton`, `Listbox`, `Combobox`, `Dialog`, `AlertDialog`, `Tree`, `Grid`, `Tooltip`,
`RadioGroup`, `Slider`, `SpinButton`.

```scala
import wvlet.uni.test.empty

class ModelPickerTest extends DomTestSupport:
  test("the model picker follows the listbox pattern") {
    val m = mount(
      Select(Rx.variable("sonnet"), options = Seq("haiku", "sonnet"), optionLabel = s => s).withLabel("Model")
    )
    fireEvent.click(m.get("button"))
    settle()
      .flatMap(_ => checkPattern(org.scalajs.dom.document.querySelector("[role=listbox]"), AriaPattern.Listbox))
      .map(_ shouldBe empty)
  }
```

## Files that survive reloads (OPFS)

`Opfs` keeps files in the browser's origin private file system, on pages and in workers. Every
operation returns a cold `Rx`, so return it, run it, or embed it. Check `Opfs.isSupported` first: it
needs a secure context and `createWritable`. `BlobSource` reads Parquet from those files, or from any
`Blob` or `File`.

```scala reset
import wvlet.uni.cloud.parquet.{BlobSource, Parquet, ParquetFile}
import wvlet.uni.io.{IOPath, Opfs}
import wvlet.uni.rx.Rx

def save(bytes: Array[Byte]): Rx[Unit] = Opfs.writeBytes("cache/events.parquet", bytes)
val files: Rx[Seq[IOPath]]             = Opfs.list("cache")
val opened: Rx[ParquetFile]            =
  BlobSource.ofOpfs("cache/events.parquet").flatMap(source => Parquet.openAsync(source))
```

In a dedicated worker, `Opfs.openSync` and `openSyncForRead` open a file for synchronous access in
place. Other uses of the file fail until it is closed; `closeAsync` completes when they work again.
`BlobSource.ofOpfsSync` feeds the synchronous Parquet readers.

```scala
val updated: Rx[Unit] = Opfs
  .openSync("data/pages.bin")
  .flatMap { file =>
    file.write(0, Array[Byte](1, 2, 3))
    file.append(Array[Byte](4))
    file.closeAsync
  }
val parquet: Rx[ParquetFile] =
  BlobSource.ofOpfsSync("cache/events.parquet").map(source => Parquet.open(source))
```

## Mistakes to avoid

- **A JVM project.** uni-dom and uni-ui are Scala.js only.
- **`new` or a virtual-DOM mindset.** Write `Button("Save")`, not `new Button(...)`. Don't rebuild
  the whole tree on every change: embed `Rx` values where the DOM should change.
- **Rendering a list with `rx.map(_.map(...))`.** That rebuilds every row on each change. Use
  `each`/`eachRx` with a key.
- **Setting a `style` attribute on a component.** That replaces the component's own style. Use
  `styleAttr += ...` and `cls += ...` instead.
- **Forgetting `uni-ui.css`.** The components are unstyled and overlays misplace without it.
- **jsdom.** Test in headless Chromium (`UniPlaywrightPlugin`).
