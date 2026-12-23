# Skip elements that CSS hides in focus return and Reorder

## Goals

- After a dialog's action deletes the row that opened it, focus goes to the next row even when hidden controls are around.
- Alt+Arrow in a standalone `Reorder` list steps past an item that CSS hides.

## Background

- When an overlay opens, uni-ui records how many focusable elements come before the one that opened it. Hidden ones counted too.
- `Reorder` treated every mounted item as shown.

## Design

Lane: Express, two fixes with a clear diagnosis.

- Both use one check, the browser's `checkVisibility`. It also sees an element whose parent is hidden, which a computed style doesn't show.
- The recorded place counts only the elements that show, so hidden ones no longer shift it.

## Not changed: elements added to `<body>` while a dialog is open

- They stay live. Making them `inert` would break popups that other libraries add there from inside a dialog, such as a date picker, and an app's own portals.
- The cost of leaving them live is small, and an app can set `inert` on its own elements. The overlay docs now say so.
