---
description: CodeEditor for Scala.js — a lightweight code editor with syntax colors, completion, hover docs, line numbers, gutter markers, key bindings, and auto height, with syntax rules in pure Scala.
---

# Code Editor

`CodeEditor` edits code in the browser: syntax colors, line numbers, markers in the gutter, key
bindings, and the editing helpers people expect from a code editor. It is a uni-ui component with
no JavaScript dependency, sized for query editors and notebook cells.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.text.syntax.Language
import wvlet.uni.ui.*
import scala.language.implicitConversions

val query = Rx.variable("select * from orders")
val runs  = Rx.variable(0)

CodeEditor(query)
  .withLanguage(Language.sql)
  .withLineNumbers()
  .withKeyBinding("Mod-Enter", () => runs.update(_ + 1))
```

A SQL editor with markers and a key binding. The Code tab shows its source:

<UiGallery story="code-editor/sql" embed height="320px" />

## Options

| Method | What it does |
|--------|--------------|
| `.withLanguage(language)` | Colors the text; takes a `Language` or an `Rx[Language]` to switch at run time |
| `.withLineNumbers()` | Shows line numbers in the gutter |
| `.withMarkers(rx)` | Shows a `LineMarker(line, kind, message, clickable)` per line. Markers move with their line while people edit; `.onMarkerClick(i => ...)` gets the index of a clicked marker |
| `.withKeyBinding(keys, action)` | Runs `action` on a key such as `Mod-Enter` (⌘ on macOS, Ctrl elsewhere), `Ctrl-Enter`, or the chord `Ctrl-J Ctrl-R`. A binding takes precedence over the editor's own keys |
| `.withAutoHeight(min, max)` | Sizes the editor to its text, for notebook cells; otherwise it fills its container |
| `.withWordWrap()` | Wraps long lines instead of scrolling sideways |
| `.withReadOnly(rx)` | Text can be selected and copied, not edited; key bindings still run |
| `.noSuggestWhileTyping()` | The completion list opens only on a trigger character or the completion keys, not while typing a word |
| `.withIndentUnit(s)`, `.withLabel(s)`, `.withPlaceholder(s)`, `.onFocus(f)`, `.onChange(handler)` | As in `Textarea` |

On a mounted editor, `cursor` gives the 1-origin `TextPosition(line, column)`, `selectedText` the
selection, and `focus()` and `revealLine(n)` move to it.

## Editing helpers

- Typing `(`, `[`, `{`, or a quote inserts its closing pair; typing the closing character steps over it, and Backspace removes an empty pair.
- Enter keeps the line's indent, and indents one more level after an opening bracket. A line
  that stays blank keeps no trailing spaces.
- A closing bracket typed on a blank line lines up with the line of its opening bracket, and steps
  over the closing bracket the editor put on the next line.
- Tab indents the selected lines and Shift-Tab outdents them. Press Esc and then Tab to move focus out of the editor.
- Mod-/ comments the selected lines out, or back in.
- Alt-Up and Alt-Down move the cursor line or the selected lines; Shift-Alt-Up and Shift-Alt-Down copy them above or below.
- Mod-F opens the find bar at the top right; see [Find and replace](#find-and-replace).
- Ctrl-Space or Alt-Esc opens the completion list; see [Completion and hover](#completion-and-hover).
- F8 and Shift-F8 move to the next and previous marker and show its message, and Alt-Enter activates a clickable marker. Screen readers read the message of the cursor line's marker as the field's description.

The editor keeps its own undo history. Mod-Z undoes, and Shift-Mod-Z (or Ctrl-Y outside macOS)
redoes; the Edit and context menus work too. Typing is undone a word at a time, an IME commit and
each helper's change are one step, and undo puts the cursor and selection back where they were
before the edit (redo, where the edit left them). When the app sets `text`, the history starts
over.

While the editor has focus, it highlights the cursor line (`.uni-code-current-line`) and, when the
cursor is next to a bracket, that bracket and its partner (`.uni-code-bracket-match`). Brackets in
strings and comments don't pair. The colors are the `--uni-code-line-highlight` and
`--uni-code-bracket-match` tokens.

## Find and replace

Mod-F opens a find bar over the editor's top right, filled with the selected text when the
selection is on one line. It finds plain text, ignoring case until the **Aa** button is pressed,
and shows the match count. Enter and Shift-Enter step to the next and previous match, which is
selected in the text, so Esc returns to the text with the match selected.

Alt-Mod-F (and Ctrl-H outside macOS) also opens the replace row. **Replace** (or Enter in the
replace field) replaces the current match and selects the next one; **All** (or Alt-Mod-Enter)
replaces every match in one undo step. A read-only editor has no replace row.

Undo in the text undoes the text's edits only, never typing in the find fields, and undo in a find
field never reaches the text.

The bar is `.uni-code-find`, with `data-state="open"` and `data-replace="true"` while each part
shows, and `data-results="none"` when the query has no match. While it is open, the editor has `data-find="open"` and its text starts below the bar, so
the bar never covers the first line. Matches are `.uni-code-find-match` boxes in the decorations layer, the selected one with
`data-state="current"`; their colors are the `--uni-code-find-match` and
`--uni-code-find-match-current` tokens.

## Completion and hover

A language gets completion and hover docs from a `LanguageSupport`, attached with
`Language.withSupport`. Both methods take the text and a 0-origin offset and return an `Rx`, so the
answer can come from a compiler in the page or from a server:

```scala
import wvlet.uni.rx.Rx
import wvlet.uni.text.syntax.*

val support =
  new LanguageSupport:
    override def triggerCharacters = Set('.')
    override def complete(text: String, offset: Int) = Rx.const(
      Seq(
        CompletionItem("users", CompletionKind.Struct),
        CompletionItem("count", CompletionKind.Function, "(x) -> bigint", Some("count($0)"))
      )
    )
    override def hover(text: String, offset: Int) = Rx.const(
      Some(HoverInfo("`count(x)`: the number of rows where `x` is not null"))
    )

CodeEditor(query).withLanguage(Language.sql.withSupport(support))
```

<UiGallery story="code-editor/completion" embed height="300px" />

- The list opens when you pause while typing a word, as in Monaco, but not inside strings, comments, or numbers. Esc closes it until the next word. The list hides when its only item is the word as typed, so Enter after `from` starts a new line. `.noSuggestWhileTyping()` turns this off for one editor; a support that is too slow to ask for every word overrides `suggestWhileTyping` to `false`.
- The list also opens on a trigger character, Ctrl-Space, or Alt-Esc (macOS uses Ctrl-Space to switch input sources). Typing narrows it to the items whose label starts with the word before the cursor, in the order the support gave them.
- Up and Down move, Enter or Tab inserts, and Esc or a click in the text closes the list. The item replaces the word before the cursor; `$0` in `insertText` marks where the cursor goes. Undo takes an insertion back in one step.
- `CompletionKind` follows LSP's numbering: `CompletionKind.fromLsp(3)` is `Function`.
- Resting the pointer on text for 300 ms shows the hover's Markdown in a card. `HoverInfo.withRange(start, end)` anchors the card to that text, and the card stays open while the pointer is over it. A fenced code block in the Markdown is colored when its fence names the editor's language or a built-in one, as in ```` ```sql ````.
- When a newer request starts, the editor drops the answer of the older one.

## Languages

These languages are built in:

| Language | Colors | Spans lines |
| --- | --- | --- |
| `Language.sql` | Keywords, types, strings, numbers | Block comments |
| `Language.json` | Keys as properties, values | — |
| `Language.scala` | Keywords, `def` names, types, annotations, `$x` and `${...}` in strings | Nested block comments, `"""` strings |
| `Language.yaml` | Keys, values, anchors, tags | Block scalars (`\|`, `>`) |
| `Language.markdown` | Headings, lists, emphasis, code spans, links; fenced code in the fence's language | Fenced code, HTML comments |
| `Language.shell` | Keywords, builtins, `$variables`, quotes | Quoted strings, here-documents |
| `Language.python` | Keywords, `def` and class names, builtins, decorators, f-string fields | `"""` and `'''` strings |
| `Language.javascript`, `Language.typescript` | Keywords, types, regular expressions, `${...}` in templates, JSX tags | Template literals, block comments |
| `Language.java` | Keywords, primitive types, annotations | Text blocks, block comments |
| `Language.kotlin` | Keywords, `fun` names, annotations, `$x` and `${...}` in strings | `"""` strings, nested block comments |
| `Language.html` | Tags, attributes, entities; `<script>` as JavaScript and `<style>` as CSS | Tags, comments, `<script>`, `<style>` |
| `Language.xml` | Tags, attributes, entities, CDATA, processing instructions | Tags, comments, CDATA |
| `Language.css` | Selectors, properties, `--variables`, numbers with units, at-rules | Block comments |
| `Language.toml` | `[table]` headers, keys, strings, numbers, dates | `"""` and `'''` strings, arrays |
| `Language.ini` | `[section]` headers, keys, values, `;` and `#` comments | — |
| `Language.plainText` | Nothing | — |

`Language.builtIn` finds them by name, and by the aliases `yml`, `md`, `sh`, `bash`, `py`, `js`,
`jsx`, `mjs`, `cjs`, `ts`, `tsx`, `mts`, `kt`, `kts`, `htm`, `svg`, and `cfg`, such as
the info string of a Markdown fence. A fence with any other info string colors its code as one
string.

A language is a set of regular-expression rules per state, in the style of Monarch and TextMate
grammars:

```scala
import wvlet.uni.text.syntax.*

val dotenv = Language("dotenv")
  .withTokenizer(
    RuleTokenizer(
      SyntaxState(
        "root",
        Seq(
          SyntaxRule("#.*", TokenKind.Comment),
          SyntaxRule.groups("([A-Za-z_][A-Za-z0-9_]*)(=)", TokenKind.Property, TokenKind.Operator),
          SyntaxRule("\"[^\"]*\"", TokenKind.String)
        )
      )
    )
  )
  .withLineComment("#")
```

- `SyntaxRule(pattern, kind)` colors a match; `.push(state)`, `.pop`, and `.switchTo(state)` move between states, for block comments and strings that span lines.
- `SyntaxRule.classify(pattern)(f)` picks the kind from the matched text, to tell keywords from identifiers.
- `SyntaxRule.groups(pattern, kinds*)` colors each capturing group with its own kind.
- For a language that rules can't express, implement `Tokenizer.tokenizeLine(line, state)` yourself.

The editor re-tokenizes only the lines an edit changes, and the lines after them until the state
settles.

`TokenKind` values map to the `--uni-code-*` color variables, so one theme fits every language;
`data-code-theme` picks a preset palette (see [Code colors](./theming#code-colors)). The same
rules render static HTML, for docs pages or chat messages:

```scala
SyntaxHighlighter.toHtml("select 1", Language.sql)
// <span class="uni-code-keyword">select</span> <span class="uni-code-number">1</span>
```

Language files are shared code, so they also run on the JVM and Scala Native.

## How it works

The text is a plain `<textarea>` with transparent text, over a layer that draws the colored lines.
The browser keeps typing, IME input, selection, the clipboard, and screen-reader support, and the
editor draws the colors, the gutter, and the marker messages. That is why `CodeEditor` stays small,
and also why it fits documents of up to a few thousand lines rather than very large files.
