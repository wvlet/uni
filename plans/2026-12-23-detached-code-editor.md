# Run CodeEditor and DataTable cell focus in a detached Dock window

## Goals

- `CodeEditor` and `DataTable` work the same in a panel detached into its own window as in the page, and again after the panel comes back.

## Background

- A detached window has its own `document`, focus, timers, and frames. The editor asked the page for these, so in a detached window it had no caret line, no list while typing, no Undo or Redo menu items, and stale lines after a page resize; `DataTable` could not find its active cell.
- Mod-Z already worked there, since the editor keeps its own history. Only the browser's menu items did not.
- The page's timers slow down, and its frames stop, while another window covers it.

## Design

Lane: Express. A bug fix with a confirmed diagnosis, pre-approved for this goal run.

- Take the document and window from the mounted element, as `TerminalView` does.
- Timers run in the element's window and are canceled there, since timer ids are per window.
- An element unmounted right after it rendered gets no `onMount`. Without this, `mount` followed by `detach` mounted the editor on the removed element and left its cards in the page.
- Undo steps still start over when a panel moves between windows, because the text area is a new element.

## Alternatives and Why Not?

- **Swap a global "current document" while the panel is detached.** Both windows are live at once, so there is no single current one.
