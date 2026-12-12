# Built-in syntax for Scala, YAML, Markdown, and shell

## Goals

- Color Scala, YAML, Markdown, and shell in `CodeEditor` and `SyntaxHighlighter.toHtml` without each app writing its own rules.
- Move toward replacing Wvlet's Monaco playground: its docs, configs, and snippets are in these four languages.

## Background

- PR #1302 shipped the rule DSL (`RuleTokenizer`, states, `SyntaxRule.groups`) with SQL and JSON.
- Rules can't use look-around (Scala Native's regex engine lacks it).
- `^` doesn't help in a rule: matching starts at a region, so `^` matches at every position. Line-start constructs (Markdown headings, YAML `---`) need a state that only the first token of a line sees.
- An editor re-colors from an edit until the line state settles, so the end-of-line state must be exact and small.

## Design

Lane: Express — new built-in language data plus tests and docs; no UI behaviour change, no always-gate area, and `CodeEditor.scala` is untouched.

- One file per language, as `RuleTokenizer` rules: `ScalaSyntax`, `YamlSyntax`, `MarkdownSyntax`, `ShellSyntax`. Each gets a `lazy val` on `Language` and an entry in `Language.builtIn`.
- `builtIn` also maps the common aliases (`yml`, `md`, `sh`, `bash`), so Markdown fence names and file extensions resolve.
- Multi-line constructs are tokenizer states: Scala nested block comments and triple-quoted strings (with `$x` and `${...}`), Markdown fenced code and multi-line HTML comments, shell quoted strings and here-documents, YAML block scalars (`|`, `>`).
- Constructs whose end depends on text from an earlier line (a here-doc delimiter, a block scalar's indentation) keep that text in the state name, such as `heredoc:EOF` or `block:2`. A thin private tokenizer around the rules handles those lines.
- States that must end with the line (Scala single-line interpolated strings, Markdown's "rest of the line" state) are cut at the line end, so an unclosed `s"` while typing doesn't color the following lines.
- Mapping to the shared `TokenKind`s, so one theme fits: Scala `def` names → Function, type names and capitalized identifiers → Type, annotations → Tag; YAML keys → Property, plain values → String; Markdown headings and strong → Keyword, emphasis → Variable, code → String, link targets → Tag; shell builtins → Function, `$vars` → Variable.
- Line comments: `//` for Scala, `#` for YAML and shell, none for Markdown. Closing pairs: brackets plus `"` (Scala), `"` `'` (YAML), `` ` `` (Markdown), `"` `'` `` ` `` (shell).
- Code inside Markdown fences colors as a plain string; nested languages are out of scope (as is the MarkdownConfig highlighter hook).
- Tests: per-language `SyntaxHighlighterTest` cases on JVM, JS, and Native, including the multi-line states. Docs: the Languages section of `docs/dom/code-editor.md` lists the new languages. No gallery story in this PR.

## Alternatives and Why Not?

- **A public "line-scoped state" option in the DSL.** Useful, but it is a new API to design; keep the helper private and revisit when a user-defined language needs it.
- **Highlight fenced code with the fence's language.** Needs nested tokenizer states; a follow-up once the Wvlet playground needs it.
