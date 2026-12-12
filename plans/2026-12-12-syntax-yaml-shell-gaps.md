# Close YAML and shell highlighting gaps

## Goals

- Fix three known gaps from #1304 so YAML and shell in the Wvlet playground color like Monaco does.
- Record the `^` trap for rule authors in `design/ui.md`.

## Background

- Each line is tokenized from the state the previous line ended in; an editor stops re-coloring once end states match, so states must be exact and small.
- YAML lines always restart from `root`, so an unclosed quoted string ends with its line.
- Shell `$(...)` pops at the first `)`, including a `case` pattern's `)`.
- The here-document state holds one delimiter, so `cat <<A <<B` drops `A`.

## Design

Lane: Express — fixes with a clear diagnosis in built-in language data, plus a contributor note; no API or UI change.

- YAML: an unclosed `"` or `'` string carries a `dquote` / `squote` state to the next line; keys match only closed quoted strings, so an open string's `: ` isn't a key.
- Shell: `case` inside `$(...)` enters a state where `(` and `)` are pattern punctuation, until `esac`; nested `case` nests. Word boundaries without look-around: a longer word starting with `case`/`esac` is matched first as a plain word.
- Shell: each here-document on a line pushes its own `heredoc:X` state, the first on top, so the documents end in order.
- `design/ui.md`: `^` matches at every position in a rule (anchoring bounds on the matcher region); line-start constructs need a line-start state cut at the line end, as in `LineScopedTokenizer`. Look-around is unavailable on Scala Native.
- Tests: `SyntaxHighlighterTest` cases for each gap, on JVM, JS, and Native.
