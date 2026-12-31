---
description: CodeEditor for Scala.js, a lightweight code editor with syntax colors, completion, hover docs, line numbers, gutter markers, key bindings, and auto height, with syntax rules in pure Scala.
---

# Code editor

`CodeEditor` edits code in the browser, with syntax colors, line numbers, markers in the gutter,
key bindings, and common editing helpers. It is a uni-ui component with no JavaScript dependency,
for query editors and notebook cells. It draws only the lines near the view, so documents of tens of
thousands of lines stay responsive.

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

The live SQL editor below has markers and a key binding. The **Code** tab shows its source:

<UiGallery story="code-editor/sql" embed height="320px" />

## Options

| Method | What it does |
|--------|--------------|
| `.withLanguage(language)` | Colors the text. Takes a `Language`, or an `Rx[Language]` to switch at run time |
| `.withLineNumbers()` | Shows line numbers in the gutter |
| `.withMarkers(rx)` | Shows a `LineMarker(line, kind, message, clickable)` per line. Markers move with their line during edits. `.onMarkerClick(i => ...)` gets the index of a clicked marker |
| `.withKeyBinding(keys, action)` | Runs `action` on a key such as `Mod-Enter` (⌘ on macOS, Ctrl elsewhere), `Ctrl-Enter`, or the chord `Ctrl-J Ctrl-R`. A binding overrides the editor's own keys |
| `.withAutoHeight(min, max)` | Sizes the editor to its text, for notebook cells. Without it, the editor fills its container |
| `.withWordWrap()` | Wraps long lines instead of scrolling sideways |
| `.withReadOnly(rx)` | Text can be selected and copied, but not edited. Key bindings still run |
| `.withFolding()` | Lets people close blocks of a read-only editor. See [Folding](#folding) |
| `.noSuggestWhileTyping()` | The completion list opens only on a trigger character or the completion keys, not while typing a word |
| `.withIndentUnit(s)` | The text that Tab inserts, two spaces by default |
| `.onFocus(f)` | Runs `f` when the editor gets the focus |
| `.withLabel(s)`, `.withPlaceholder(s)`, `.onChange(handler)` | As in `Textarea` |

On a mounted editor, `cursor` returns the 1-origin `TextPosition(line, column)`, and
`selectedText` returns the selection. `focus()` focuses the editor, and `revealLine(n)` scrolls to
line `n`. `foldAll()` and `unfoldAll()` close and open the [blocks](#folding) of a read-only editor.

## Editing helpers

- Typing `(`, `[`, `{`, or a quote inserts its closing pair. Typing the closing character steps
  over it, and Backspace removes an empty pair.
- Enter keeps the line's indent, and indents one more level after an opening bracket.
- Tab indents the selected lines, and Shift-Tab outdents them. To move focus out of the editor,
  press Esc and then Tab.
- Mod-/ comments the selected lines out, or back in. HTML, XML, and CSS get one block comment
  around the lines. Block comments don't nest, so lines that mix code and comments stay as they are.
- Alt-Up and Alt-Down move the selected lines. Shift-Alt-Up and Shift-Alt-Down copy them.
- Mod-F opens the find bar. See [Find and replace](#find-and-replace).
- Ctrl-Space or Alt-Esc opens the completion list. See [Completion and hover](#completion-and-hover).
- F8 and Shift-F8 move to the next and previous marker and show its message. Alt-Enter activates a
  clickable marker.
- Mod-Z undoes, and Shift-Mod-Z or Ctrl-Y redoes. The browser's Undo and Redo menu items work too.
  When the app sets `text`, the undo history starts over. When the editor moves to another place on
  the page, or its Dock panel to a window of its own, the undo steps, the selection, the scroll
  position, and the find bar move with it.

While the editor has focus, it highlights the cursor line and the bracket pair next to the cursor.
To change their colors, set `--uni-code-line-highlight` and `--uni-code-bracket-match`.

## Find and replace

Mod-F opens a find bar at the editor's top right. The bar finds plain text by default and
shows the match count. Case is ignored until you press the **Aa** button. Enter and Shift-Enter
select the next and previous match. The current match has an outline.

The other buttons narrow the search:

- **ab** matches whole words only.
- **.\*** reads the query as a JavaScript regular expression, which matches within a line. In the
  replacement, `$1` is the first group and `$&` is the whole match.
- **≡** searches only the selected text, or the whole lines of a selection that spans lines. Select
  text before or after you open the bar, then press it. The searched part stays highlighted, and
  follows your edits.

Alt-Mod-F, or Ctrl-H outside macOS, also opens the replace row. **Replace** replaces the current
match and selects the next one. **All** replaces every match in one undo step. A read-only editor
has no replace row.

The bar is `.uni-code-find`, matches are `.uni-code-find-match`, and the searched part is
`.uni-code-find-scope`. To change the match colors, set `--uni-code-find-match` and
`--uni-code-find-match-current`.

## Folding

With `.withFolding()`, a read-only editor shows an arrow in the gutter for each block of code:

```scala
CodeEditor(query)
  .withLanguage(Language.sql)
  .withLineNumbers()
  .withReadOnly(true)
  .withFolding()
```

<UiGallery story="code-editor/folding" embed height="480px" />

- Click an arrow to close its block. The first line stays, with a **⋯** badge at its end. Click the
  arrow or the badge to open the block again.
- A click on an arrow also moves the cursor to that line, unless text is selected.
- On macOS, ⌥⌘[ closes the block at the cursor, and ⌥⌘] opens it. Elsewhere, press Ctrl-Shift-[ and
  Ctrl-Shift-]. Press the closing key again to close the block around it.
- To close or open all blocks, add Shift on macOS, or Alt elsewhere. An app can call `foldAll()` and
  `unfoldAll()`.

A block is the lines between two brackets, or the lines indented deeper than the line before them.
Brackets in strings and comments don't count.

Closing a block changes only the view. `text`, line numbers, `cursor`, and `selectedText` stay those
of the whole text, and a copy across a closed block includes its hidden lines. Find counts hidden
matches too. Typing a query leaves blocks closed. Enter on a hidden match, F8 to a hidden marker, and
`revealLine(n)` open the blocks around it.

All blocks open when the editor becomes editable. When the app changes `text` above, below, or
inside a closed block, the block stays closed. A change that includes its first line opens it.

The arrow is in `.uni-code-fold-slot`, with `data-fold` set to `open` or `closed`. The badge is
`.uni-code-fold-badge`.

## Completion and hover

A language gets completion and hover docs from a `LanguageSupport`. Attach it with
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

- The list opens when you pause while typing a word, but not inside strings, comments, or
  numbers. To turn this off for one editor, call `.noSuggestWhileTyping()`. If a support is too
  slow to ask for every word, override `suggestWhileTyping` to `false`.
- The list also opens on a trigger character, Ctrl-Space, or Alt-Esc. Typing narrows it to the
  items whose label starts with the word before the cursor.
- Up and Down move in the list, Enter or Tab inserts, and Esc closes the list. The item replaces
  the word before the cursor. `$0` in `insertText` marks where the cursor goes.
- `CompletionKind` follows the LSP numbering: `CompletionKind.fromLsp(3)` is `Function`.
- When the pointer rests on text, the editor shows the hover's Markdown in a card.
  `HoverInfo.withRange(start, end)` anchors the card to that text.

## Languages

These languages are built in:

| Language | Colors | Spans lines |
| --- | --- | --- |
| `Language.sql` | Keywords, types, strings, numbers | Strings, block comments |
| `Language.json` | Keys as properties, values | — |
| `Language.scala` | Keywords, `def` names, types, annotations, `$x` and `${...}` in strings | Nested block comments, `"""` strings |
| `Language.yaml` | Keys, values, anchors, tags | Block scalars (`\|`, `>`), plain and quoted scalars |
| `Language.markdown` | Headings, lists, emphasis, code spans, links, and fenced code in the fence's language | Fenced code, HTML comments |
| `Language.shell` | Keywords, builtins, `$variables`, quotes | Quoted strings, here-documents |
| `Language.python` | Keywords, `def` and class names, builtins, decorators, f-string fields | `"""` and `'''` strings |
| `Language.javascript`, `Language.typescript` | Keywords, types, regular expressions, `${...}` in templates, JSX tags and text | Template literals, block comments, JSX tags and text |
| `Language.java` | Keywords, primitive types, annotations | Text blocks, block comments |
| `Language.kotlin` | Keywords, `fun` names, annotations, `$x` and `${...}` in strings | `"""` strings, nested block comments |
| `Language.html` | Tags, attributes, entities, `<script>` as JavaScript, and `<style>` as CSS | Tags, comments, `<script>`, `<style>` |
| `Language.xml` | Tags, attributes, entities, CDATA, processing instructions | Tags, comments, CDATA |
| `Language.css` | Selectors, properties, `--variables`, numbers with units, at-rules | Block comments |
| `Language.toml` | `[table]` headers, keys, strings, numbers, dates | `"""` and `'''` strings, arrays |
| `Language.ini` | `[section]` headers, keys, values, `;` and `#` comments | — |
| `Language.plainText` | Nothing | — |

`Language.builtIn` finds them by name, or by aliases such as `yml`, `md`, `sh`, `py`, `js`, and
`ts`.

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

- `SyntaxRule(pattern, kind)` colors a match. `.push(state)`, `.pop`, and `.switchTo(state)` move
  between states, for block comments and strings that span lines.
- `.ahead` after one of these changes the state without coloring the match, so a rule can look at
  what follows on the line. The rules of the new state color the text.
- `SyntaxRule.classify(pattern)(f)` selects the kind from the matched text, to tell keywords from
  identifiers.
- `SyntaxRule.groups(pattern, kinds*)` colors each capturing group with its own kind.
- For a language that rules can't express, implement `Tokenizer.tokenizeLine(line, state)` yourself.
- An editor comments lines out with `.withLineComment(prefix)`, or with
  `.withBlockComment(open, close)` when the language has no line comment.

Give strings with escapes a state of their own, with one rule for plain text and one for escapes. It
colors strings of any length on every platform:

```scala
val greeting = Language("greeting").withTokenizer(
  RuleTokenizer(
    SyntaxState(
      "root",
      Seq(
        SyntaxRule("\"", TokenKind.String).push("string"),
        SyntaxRule("[A-Za-z]+", TokenKind.Identifier)
      )
    ),
    SyntaxState(
      "string",
      Seq(
        SyntaxRule("\"", TokenKind.String).pop,
        SyntaxRule("[^\"\\\\]+", TokenKind.String),
        SyntaxRule("\\\\.", TokenKind.Constant)
      ),
      TokenKind.String
    )
  )
)
```

A state continues on the next line, so an open string runs on until its closing quote. When strings
can't span lines, end the state with the line:

```scala
val singleLineStrings: Tokenizer = (line, state) =>
  val tokens = greeting.tokenizer.tokenizeLine(line, state)
  if tokens.endState.top == "string" then
    tokens.copy(endState = tokens.endState.pop)
  else
    tokens
```

`TokenKind` values map to the `--uni-code-*` color variables, so one theme fits every language.
`data-code-theme` selects a preset palette. See [Code colors](./theming#code-colors). The same
rules render static HTML, for docs pages or chat messages:

```scala
SyntaxHighlighter.toHtml("select 1", Language.sql)
// <span class="uni-code-keyword">select</span> <span class="uni-code-number">1</span>
```

Language definitions are shared code, so they also run on the JVM and Scala Native.
