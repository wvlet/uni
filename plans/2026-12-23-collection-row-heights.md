# Rows of different heights in lists, trees, and tables

## Goals

- Let an app show rows of different heights, such as log entries of several lines, and keep fixed-height lists as fast as they are.

## Background

- `VirtualList`, `Tree`, and `DataTable` share one windowed list. It finds the rows in view by dividing the scroll position by the row height.

## Design

Lane: Standard, pre-approved by the goal's lane prompt.

- **API:** `.withRowHeights(row => pixels)` on all three. Without it, nothing changes.
- **Lookup:** running totals of the heights, computed when the rows change, and a binary search for the scroll position. Fixed heights keep the division and need no work per row.
- **Rows change:** other heights put other rows at the same scroll position, so the list measures its view again before it renders the new rows.

## Alternatives and Why Not?

- **Measure each rendered row:** needs no height function and handles wrapped text, but rows not yet seen have only a guessed height, so the scrollbar and jumps shift as the user scrolls. It can be added later on the same lookup.
