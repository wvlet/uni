# Line up and scroll DataTable as its content and sort change

## Goals

- Fix four known DataTable limitations: a header text out of line with end-aligned cells, an auto height that misses header changes, rows briefly ordered by the wrong sort, and column moves that leave the active cell outside a `ScrollArea`.

## Background

- Rows derived from the sort can subscribe to it after the table does (`source.flatMap(_ => sort.map(topRows))`). Then the table first orders the old rows by the new sort. The order lasts only within the task, but the extra row move drops the focus from a field in the row, which a test reproduces.
- `Windowing.revealSpan` clamped at 0, but `scrollLeft` is negative in a right-to-left box, so moving back one column jumped to the first.

## Design

Lane: Express. Each is a bug fix with a failing test first, and no public API changes.

- **Header text:** the sort icon of an end-aligned header comes before the text. It uses `order`, so a label that is too long still shows its start. Centered headers keep the icon after the text.
- **Auto height:** the list's resize observer also watches its header and footer.
- **Sort order:** the table and the tree use `rows.flatMap(xs => sort.map(...))` instead of `join`. Each rows value takes a new subscription to the sort, so the sort always arrives last.
- **Column moves:** after scrolling itself, the table scrolls the `ScrollArea` around it to the same column.

## Alternatives and Why Not?

- **Reserve the icon's width in end-aligned cells:** it moves every cell to fix the header.
- **Reverse the header button's row:** a label that is too long would lose its start.
