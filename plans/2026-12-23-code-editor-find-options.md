# CodeEditor find: whole word, regular expression, and in selection

## Goal

The find bar only finds plain text in the whole document. Add three toggles next to **Aa**.

## Design

- `FindPattern` compiles the query to one JavaScript regular expression. Plain text is quoted, so all
  options share one matcher. Matches stay within a line and carry their own length.
- Whole word adds edges around the query in the regular expression, by Unicode letters and digits,
  because `\b` knows only ASCII letters.
- An invalid pattern shows "Invalid pattern" and has no matches.
- With a regular expression, the replacement expands `$1` and `$&`.
- `FindScope` is the searched part. A selection of several lines takes them as a whole. It moves with
  the text on each edit, by the lines that `CodeLines.update` reports as changed.
- The bar's buttons wrap in a narrow editor.

## Out of scope

Matches that span lines, and keyboard shortcuts for the toggles.
