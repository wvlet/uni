# Select a rectangle of DataTable cells

## Goals

- Let a user select a block of cells in a grid of results, to copy or summarize it, with the keys and clicks they know from spreadsheets.

## Background

- `withSelectedCell` selects one cell. The table sorts its rows itself, so an app can't tell which rows lie between two cells.

## Design

Lane: Standard, pre-approved by the goal's lane prompt.

- **User flow:** the user clicks a cell, then presses Shift with an arrow key, Home, End, PageUp, or PageDown, or Shift+clicks another cell. The rectangle between them is highlighted. Ctrl+A selects every cell, and Escape clears.
- **API:** `withSelectedCells(RxVar[Option[CellRange[K]]])`, beside `withSelectedCell`. Setting one replaces the other. `onChange` sees the key `selectedCells`.
- **State:** a `CellRange` has its two corners, the row keys in shown order, and the column ids, so an app can copy it without knowing the sort.
- **Sorting:** the same cells stay selected, as with `withMultiSelect`.
- **Anchor:** Shift extends from the anchor while the active cell is the range's moving corner. After a move without Shift, a new range starts at the active cell.
- **ARIA:** the grid has `aria-multiselectable="true"`, and each selected cell has `aria-selected="true"`.
- `onSelect` runs for a plain click or Enter, not when Shift extends the range, as with rows.

## Alternatives and Why Not?

- **Change `withSelectedCell`'s variable to a range:** breaks apps that store one cell.
- **Keep only the two corners:** the app couldn't list the selected rows, and a sort would select other cells.
- **Several separate ranges with Ctrl+click:** no request for it yet.
