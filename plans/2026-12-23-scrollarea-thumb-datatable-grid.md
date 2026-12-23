# Vertical ScrollArea thumb and a grid style for DataTable

## Goals

- Let a scroll area hide its vertical scrollbar as it does the horizontal one.
- Let a query result look like a grid: lines between cells, a shaded header, and columns no wider than their content.

## Background

- Both are opt-in. The user approved them without a prototype card on 2026-12-23, with screenshots in the PR.
- A table renders only the rows in view, and each row is its own CSS grid. CSS alone can't size a column across rows, and a column sized by the rows in view would change width while scrolling.

## Design

Lane: Standard, pre-approved by the goal's lane prompt.

- **`ScrollArea(content).withVerticalScroll()`:** a second thumb over the end edge. The app bounds the area with `height` or `max-height`.
- **`DataTable.withGridStyle()`:** the lines, the shaded header, and content-width columns as one option.
- **Widths:** the table measures the header and the rendered rows before the browser paints. A wider row that scrolls into view widens its column. Columns never shrink until other rows come.
- A column stops at 400px and cuts off longer text. `Column.withWidth` overrides the measured width.
- The table's box ends at its last column. In a `ScrollArea`, the area scrolls it sideways.

## Alternatives and Why Not?

- **CSS `subgrid`:** aligns the rows without measuring, but the sticky header would be confined to its own grid row and scroll away.
- **Three separate options:** more to set for one look, and no request to mix them.
