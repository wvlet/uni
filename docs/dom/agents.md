---
description: Let an AI agent read and operate a uni-ui screen without screenshots, with UiAgent snapshots, actions, permissions, and confirmations, served as MCP tools, WebMCP, or from an Electron app.
---

# Agents

`UiAgent` lets an AI agent read and operate the components on screen, without screenshots. It
is off until the app installs it. A snapshot lists each component with a `ref`, its kind, label,
value, items, and the actions it allows now. Each action has a JSON Schema for its value. For
example, a select's `select` action lists the option labels as an `enum`.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions
import wvlet.uni.ui.agent.{AgentPolicy, UiAgent}

val agentRegion = Rx.variable("tokyo")

val form = div(
  Select(agentRegion, options = Seq("tokyo", "oregon"), optionLabel = s => s).withLabel("Region"),
  Button("Delete project").danger(UiAgent.confirm("Delete the project?")),
  Input(Rx.variable("sk-123")).withLabel("API key")(UiAgent.secret),
  div(UiAgent.hidden, Button("Billing"))
)

val agent = UiAgent.install(AgentPolicy.allowAll)
agent.snapshot()                                      // Seq[UiNode]: ref, kind, label, ...
agent.act("select:region", "select", Some("oregon")) // Rx[ActResult]
agent.changes(since = 0)                              // what people changed, and a cursor
```

- **Actions.** `press` for a button or menu item, `setText` for a text field, and `select` for a
  select, tabs, list, tree, or radio group. A checkbox has `check` and `uncheck`, a switch has
  `turnOn` and `turnOff`, and a slider or a `NumberInput` has `setValue`. A `Combobox` has `search`,
  `select`, and `clear`, and an optional `NumberInput` has `clear`. A table with preview rows has
  `showAllRows` and `showFewerRows`. The other actions are `selectCell`, `sort`, `move`, `open`, `close`,
  `dismiss` for a toast, and `run` for an open `CommandPalette`. The agent's change goes through
  the component's `onChange` with `ChangeSource.Agent`. If a handler cancels it, `act` reports
  `canceled`.
- **Long lists.** A snapshot lists the first 100 items of a component. To find another option of a
  `Combobox`, an agent runs `search` with a text. The result comes once the search is done, and its
  `node` lists the matches to `select` from.
- **Policy.** Use `AgentPolicy.allowAll`, the default, `AgentPolicy.readOnly`, or
  `AgentPolicy.allow(t => t.kind != "button")`. Snapshots list only allowed actions. A disabled
  component, or a field with `.withReadOnly(true)`, lists none.
- **Values.** An action refuses a value it can't use, and `act` says why. For example, a select
  refuses a label that isn't among its items.
- **Marks.** `UiAgent.ref("name")` sets a stable ref. Without it, the ref is `kind:label`.
  `UiAgent.hidden` removes a subtree, as `hidden`, `inert`, and `aria-hidden` do. An open dialog
  makes the page behind it `inert`, so the agent reaches only the dialog. `UiAgent.secret` shows
  the value as `<redacted>`, as every password field does. `UiAgent.confirm(message)` makes the
  agent wait while the human allows or denies the action in a dialog.
- **Guarded rows.** `.withAgentConfirm(row => Option[String])` on a `VirtualList`, `Tree`, or
  `DataTable` asks the human before an agent's `select` adds a guarded row to the selection or
  drops one from it:

  ```scala
  case class Member(name: String, role: String)
  val members = Rx.variable(Seq(Member("Ada", "admin"), Member("Bob", "viewer")))
  val chosen  = Rx.variable(Set.empty[String])

  VirtualList(members, rowHeight = 24, key = _.name, render = m => span(m.name))
    .withMultiSelect(chosen)
    .withAgentConfirm(m => Option.when(m.role == "admin")(s"Change the selection of ${m.name}?"))
  ```
- **Names.** A ref comes from the component's accessible name. A list, tree, table, select,
  radio group, dialog, or palette is named only by its own label, such as `.withLabel`, a `Field`, or a dialog's title. An
  unlabeled one reads as its kind, such as `list` or `list-2`. A toast is named by its message.
- **The palette.** An open `CommandPalette` lists every command and runs one per `run`. An agent
  can't press ⌘K, so give agents an opener, such as a button that sets `open`.
- **Item labels.** A list, tree, or table names its rows by `.withRowLabel(label)`. Without it, a
  list or tree uses its `.withTypeahead(label)` text, and otherwise the key's `toString`:

  ```scala
  case class Doc(id: Int, title: String)
  val docs = Rx.variable(Seq(Doc(1, "Plan"), Doc(2, "Notes")))

  VirtualList(docs, rowHeight = 24, key = _.id, render = d => span(d.title))
    .withTypeahead(_.title)
    .withRowLabel(d => s"${d.title} (#${d.id})") // agents see "Plan (#1)"
  ```
- **Dock.** A `Dock` is a `dock` node that contains the panels' components and lists its panels as
  `items`, with the ones on screen selected. An agent rearranges them by title:
  - `maximize` and `restore` make a panel's group fill the dock, and show every group again.
  - `move` takes `{"panel": "Log", "to": "Editor"}` and puts the panel in that group as the next tab.
  - `split` takes `{"panel": "Log", "beside": "Editor", "side": "bottom"}` and gives the panel a
    group of its own. `side` is `left`, `right`, `top`, or `bottom`.
  - `float` lifts a panel over the dock, and `dock` puts a floating one back.

  Components in a detached window are inside the `dock` node too, and `act` works on them. To let
  agents use the panels but not rearrange them, leave the `dock` kind out of the policy:
  `AgentPolicy.allow(t => t.kind != "dock")`.
- **Changes.** `agent.changes(cursor)` returns what people and app code changed since the cursor,
  without the agent's own changes. An agent can call it at the start of its turn.
  `agent.subscribe(c => ...)` sees every change as it happens.
- **Transports.** `agent.api` is the same API as JSON text (`wvlet.uni.ui.agent.UiAgentApi`).
  `MCPServer().withTools[UiAgentApi](agent.api)` serves it as MCP tools. `agent.installWebMcp()`
  registers it with the browser's WebMCP (`document.modelContext`) where the browser offers it.
  The browser adds the tools a moment later, and the result's `registered` emits their names then.
  Both transports mark `act` as consequential, and the other tools as read-only with untrusted
  content, since they return text from the page.
  In Electron, `ElectronRenderer.serve(RPCRouter.of[UiAgentApi](agent.api))` serves it to the main
  process, which can expose it as an MCP endpoint. See
  [Calling the renderer from the main process](../http/electron#calling-the-renderer-from-the-main-process).

## History and undo

`UiHistory` records the changes that components make to app state, by people, app code, and
agents. Use it to show the changes and to revert what the agent did. A stage collects the
agent's suggestions, so the human can accept or revert them together.

```scala
import wvlet.uni.ui.agent.{UiHistory, UndoStatus}

val history = UiHistory.record()
val stage   = history.stage("Suggested region")   // the agent's next changes join it
agent.act("select:region", "select", Some("tokyo"))
stage.entries.map(_.describe)                      // Seq("Agent set Region to tokyo")
stage.revert()                                     // or stage.accept()
val results = history.undoSource(ChangeSource.Agent)
results.filter(_.status == UndoStatus.Conflict)    // agent changes a person edited since
history.close()
```

- **Recorded.** `UiHistory` records each change that a component writes to app state, such as
  `selected`, `value`, `sort`, `expanded`, and `order`. Button presses and other app callbacks are
  not changes, so they are not recorded and cannot be undone.
- **Undo.** `undoSource(ChangeSource.Agent)` and `undo(entry)` go newest first. They write the
  previous value back through the component's `onChange` with `ChangeReason.Undo`, so the app can
  cancel the undo. Each `UndoResult` has a status, such as `reverted`, or `conflict` when a person
  changed the value since.
- **Dock and splitters.** `UiHistory` also undoes `Dock` layout changes and `Splitter` sizes. One
  pointer drag is one entry.
- **Behaviors on their own.** A change made by a `base` behavior that no component owns, such as a
  standalone `Reorder`, is undone through that behavior's own `onChange`.
- **Not undone.** `open`, `expanded`, and secret and password values report `unsupported`. The
  state of a component that is no longer mounted reports `missing`.
- **Stages.** One stage is open at a time, and only agent changes join it. `revert()` keeps the
  edits that a person made in the meantime. `accept()` keeps the changes.
- **App side only.** `UiAgentApi` has no undo or redo, so an agent cannot use history to get
  around the policy or a confirmation.

## Driving an Electron app over MCP

[`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness) shows the
whole path. `pnpm dev:agent` starts the app with `--agent-bridge`. The renderer installs `UiAgent`
and serves `agent.api` to the main process with `ElectronRenderer.serve`. The main process serves
it as MCP tools on `http://127.0.0.1:<port>/mcp`, and prints the URL, a bearer token, and a
`claude mcp add` line to register the endpoint with an agent. Plain `pnpm dev` starts no endpoint.

## Testing with UiAgent

Tests can drive a view the same way an agent does. Mount it with [`DomTestSupport`](./testing),
and then call `snapshot()` and `act`.
