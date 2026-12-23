# Draw only the CodeEditor lines near the view

**Goals**
- A document of tens of thousands of lines loads, scrolls, and takes typing without a visible delay.

**Background**
- The editor keeps one overlay line and one gutter row per line of text. At 10,000 lines that is 240,000 elements: about 1 s to load and 130 ms per Enter. At 50,000 lines it doesn't finish loading.
- The text area lays out every line by itself, and its own cost (about 75 to 120 ms per key at 50,000 lines) is a floor.

**Design** (pre-approved in the goal; no visible change)
- Only the lines near the view have elements. Spacers stand for the others.
- A line's position is its row number times the height of a row, measured over many rows so rounding doesn't add up.
- With word wrap, the editor counts the rows of each line by laying out its plain text once, and again when the width, the row height, or the glyph widths change.
- Coloring runs in slices of 500 lines between other events. The first 2,000 lines color at once, so shorter texts look as before.
- Texts of up to 200 lines keep an element per line.

**Alternatives and Why Not?**
- `content-visibility: auto`: still an element per line, and skipped lines need an estimated height, which drifts from the text area.
- Estimated heights with word wrap: the text area's scroll position is exact, so an estimate would shift the colors.
