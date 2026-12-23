# Keep TerminalView live and its selection in place

## Goals

- `TerminalView` works in a detached window as it does in the page: selection, drawing, and mouse release.
- Output keeps drawing while the user holds the mouse for a selection.
- A selection survives a resize, and a trip to the alternate screen and back, while its text still exists.
- A link's tooltip shows the whole URL, also on a scrollback row drawn before the URL was complete.

## Background

- Chromium restarts a held drag when the text node under either end of the selection is replaced, even when the selection is put back (#944). So today no row redraws during a drag.
- A line that scrolls off moves from the screen's element to the scrollback's, which replaces its nodes.
- A width change rewraps lines, so a (line number, column) position no longer means the same text. The emulator already carries the cursor through the rewrap.

## Design

Lane: Standard direction, pre-approved by the goal run.

- **During a drag**, only the rows at the two ends of the selection wait. Every other row redraws. Lines that scroll off stay where they are in the page until the mouse is released, so their nodes survive.
- The pane doesn't follow new output while the button is held, so the text stays under the pointer. It follows again on release if it was at the bottom.
- A resize or screen switch in the middle of a drag still waits for the release.
- **On a resize**, the emulator carries the selection's ends through the rewrap, as it does for the cursor.
- **On the alternate screen**, the normal screen's selection is set aside and comes back with it, unless the user clicked or typed in between. A selection made on the alternate screen goes away with it.
- A terminal reset drops the selection.
- **Tooltips** are refreshed from the current lines when the pointer enters a link.

## Alternatives and Why Not?

- **Draw the selection ourselves.** Loses the browser's word and line selection, copying, and autoscroll.
- **Redraw the end rows too.** Restarts the drag at the pointer, which is the bug #944 avoided.
