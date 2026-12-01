# Keep mixed inputs out of DataTable and Tree rows

## Goals

- When an app derives a table's rows from its sort, or a tree's roots from its open rows, one write must not make the component work on new rows with the old sort or open set.
- Leave `join` in place where a mixed pair has no lasting effect.

## Background

- A DOM change within one task isn't painted until the task ends, so a mixed pair is never seen directly. It matters only when the code acting on it leaves something behind: a cleared highlight, a rebuilt row, a lost focus.
- A mixed pair needs two inputs that come from one variable. `join` of independent variables also emits in two steps, but each step is a real state, which `Rx.computed` would emit too.
- Probed in headless Chromium, on origin/main:

| Site | Inputs | Result |
|---|---|---|
| DataTable rows (`rows`, `sort`, `toggled`) | rows may be derived from the app's sort variable | **Bug.** With `rows = sort.map(topRows)` and `withPreviewRows`, the active cell is cleared although its row is in both the old and new rows. Its row is rebuilt, and an input inside loses focus. Same with `Rx.computed(sort)(topRows)` as rows. Without a preview the active cell survives, but rows still move twice and the focus is lost. |
| Tree rows (`roots`, `expanded`) | roots may be derived from the app's `expanded` variable | **Bug, rarer.** The active row is cleared when the same write moves it under another opened row. With children loaded on expand (the likely use), a row is only rendered twice. |
| FoldablePane width (`open`, `width`) | both may come from one app variable | An intermediate `width` style is written and replaced in the same task. No lasting effect found. |
| ListCore rows, `aria-activedescendant`; DataTable header and cell `data-active` | private variables, some written while the rows are delivered (`active`, `onFooter`) | Steps are real states, and the results are attributes whose last value is right. No lasting effect found by reading. |
| CommandPalette rows | `query` is private, so commands can't derive from it | No mixed pair. |
| Dock float box and panel | `stack` is reset from the layout when floats rebuild; `detachedIds` is written in a chosen order | The style is recomputed at the end; `detach` relies on its write order. No lasting effect found by reading. |
| Presence | `exited` is private | No mixed pair. |
| Reorder `data-drop` | `dropVar` is private | No mixed pair. |

- Only the DataTable, Tree, and FoldablePane rows above were run in a browser. The others were classified by reading.
- Other forms of combining, searched by grep for operators and for `.get` inside functions: CommandPalette reads `active.get` and Select reads its `active` in handlers or on purpose, and FoldablePane nests `open.map`. No mixed pair of one source found.

## Design

Lane: Standard — the task asked for a design decision. The change itself turned out small.

- **User flow:** an app passes `rows = sort.map(topRows)` and `.withSort(sort)`. The user clicks a header. The new rows are only ever ordered by the new sort, so the active cell stays if its row does, and the focus too unless the row really has to move. No API change.
- **Read the current state instead of the joined copy.** `rows` is joined first, so it is delivered before the sort's own emission, and the variable already holds the new value by then. The row function reads `sort.get` (DataTable) and `expanded.get` (Tree) and uses the joined value only as a trigger.
- A prototype of this two-line change fixed every probe above, for rows given as a `map`, a `flatMap`, or an `Rx.computed`. The 86 existing collection, pattern, and change tests passed.
- **Any `Rx[Seq[A]]` keeps working.** This departs from the ADR's advice to use `computed`, so it needs the user's confirmation. `join` still triggers the function twice per write; both runs give the same order.
- **Limits:** rows that subscribe to the sort later than the table does (a `flatMap` that re-subscribes), or that arrive in a later task (a server request), can still be ordered under the new sort first. The second is a real intermediate state.
- **Nested writes:** if an earlier subscriber of the sort rewrites it during delivery, `rows = sort.map(...)` already ends with the older rows and a stale header today (measured: old rows in the old order). With this change they end as old rows in the current order. Rows given as `Rx.computed` end correct before and after. The cause is in Rx core, out of scope.
- **Leave the other sites alone.** Nothing wrong was found, and `computed` there would only save recomputations.
- Tests: one failing browser test first for each of the two bugs, plus the focus loss without a preview. No Scala doc, guide, or plugin change.
- An update to the Rx ADR records why these two sites don't use `computed`.

## Alternatives and Why Not?

- **`Rx.computed` where all inputs are state:** `rows` and `roots` are `Rx`, so it can't fix either bug. It would convert only sites that have none.
- **Extra path for an `RxState`:** two code paths with different semantics, and `sort.map(...)` stays broken. `computed` also drops equal values (rows mutated in place with `forceUpdate`), and the preview and footer writes would have to move out of the function.
- **Narrow the type to `RxState`:** breaks streams and `map`, and doesn't cover more than the two-line change.
- **Mirror into an `RxVar`:** more code (first value, errors, mount) with the same limit on late subscriptions.
- **Do nothing:** the DataTable case is an ordinary use (top rows per sort), so the cleared highlight is worth two lines.
