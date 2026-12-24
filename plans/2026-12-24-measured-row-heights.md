# Measured row heights in lists, trees, and tables

## Goals

- Let rows with wrapped text take the height their content needs, without a height function from the app.
- Keep fixed heights and `withRowHeights` as they are, in behavior and in speed.

## Background

- `VirtualList`, `Tree`, and `DataTable` share one windowed list, which needs the offset of every row to place the few it renders.
- The height of wrapped text depends on the width, the font, and the content, so only the browser knows it, and only for rendered rows.

## Design

Lane: Standard (new public API), pre-approved by the goal's lane prompt.

- **API:** `.withMeasuredRowHeights()` on all three. `rowHeight` becomes the least height of a row and the estimate for rows not seen yet. With `withRowHeights(f)` too, `f` is the estimate.
- **Style:** text in measured rows wraps, and rows get a little space above and below it.
- **When to measure:** rows are measured in the same task that renders them, before the browser paints. A `ResizeObserver` only reports later changes: an edit, a new width, a late font.
- **No jumps:** when heights change, the list corrects its scroll position in the same step, so that the row at the top of the view stays. A row that scrolls in from above grows upward instead, so that the rows already in view stay.
- **Keys:** End, PageDown, and other moves measure the rows they land on before they settle on a scroll position.
- **Lookup:** a Fenwick tree of the heights, so a new height, an offset, and the row at an offset cost O(log n).
- **Tests:** the lookup against plain sums, and browser tests of measuring, scrolling both ways, edits, resizes, keys, ARIA, and a detached window.

## Alternatives and Why Not?

- **Measure only in the `ResizeObserver` callback:** rows first rendered there are reported a frame later, so one frame shows them in the wrong place, and the browser logs a loop error.
- **The browser's scroll anchoring:** it is switched off by changes to the padding and height that place the rows.
- **Adapt the estimate to the average height seen:** it moves every row not seen yet on each update, and the scrollbar with them.
