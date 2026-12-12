# Highlight Markdown fences with the fence's language

## Goals

- Color the code in a Markdown fence with its language, as Monaco does in Wvlet's playground docs (```scala, ```yaml, ```sql, …).
- Keep end-of-line states exact, so the editor still stops re-coloring once states settle.

## Background

- Today a fence body colors as one String (`MarkdownSyntax` `fence` / `tildefence` states).
- `Language.builtIn` resolves names and the aliases `md`, `yml`, `sh`, `bash`.
- A line's tokens depend only on the line and its start `LineState`; an editor compares end states to stop re-coloring.

## Design

Lane: Standard direction given in the launch prompt (pre-approved; merge authorized there). Library-only: no `CodeEditor.scala` or UI change.

- A thin private tokenizer around the Markdown rules. When a fence opens with an info word that `builtIn` resolves (case-insensitive), the end state becomes the inner language's initial stack plus two frames: `embed:<fence>:<language>` and `root`.
- On each body line, the wrapper strips the two frames, runs the inner tokenizer on the rest, and appends them again. The inner state round-trips exactly, so end states settle as soon as the inner language's do.
- A closing fence uses the same character and is at least as long as the opening fence (CommonMark). It returns to `root` whatever the inner state is, so an unclosed inner string can't leak past the fence.
- The frame records the opening fence, so a ```` ````md ```` fence can hold a ```` ```scala ```` fence; nesting works because the inner Markdown uses the same wrapper.
- A fence with no info word or an unknown one keeps today's String coloring.
- Out of scope: a code-highlighter hook in `MarkdownConfig`.
- Tests: `SyntaxHighlighterTest` on JVM, JS, and Native: embedded Scala/YAML/shell, inner multi-line state, close inside an open inner state, nested Markdown fence, unknown language.

## Alternatives and Why Not?

- **Let `RuleTokenizer` embed languages (a rule that switches to another tokenizer).** A new public DSL feature; the wrapper covers the one case that needs it.
