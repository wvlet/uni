# Built-in syntax for Python, JavaScript/TypeScript, Java, Kotlin, HTML, CSS, XML, TOML, and ini

## Goals

- Color the languages a Wvlet playground user meets next to SQL and Scala: Python and JS/TS snippets, JVM code, web markup, and config files.
- Let Markdown fences in docs and chat (```` ```python ````, ```` ```ts ````, ```` ```toml ````) color their code, since fences resolve through `Language.builtIn`.
- Step toward the end goal: replace Wvlet's Monaco playground with Uni's `CodeEditor`.

## Background

- Direction chosen by the user on a card (2026-12-12): all four groups — Python; JavaScript/TypeScript as one grammar family (js/ts/jsx/tsx basics); Java/Kotlin; HTML/CSS/XML/TOML (ini if cheap). Code color themes follow in a separate PR.
- PRs #1304–#1306 set the pattern: one `RuleTokenizer` file per language, a `lazy val` on `Language`, an entry plus aliases in `Language.builtIn`, `SyntaxHighlighterTest` cases on JVM, JS, and Native, and a row in the Languages table of `docs/dom/code-editor.md`.
- Rule constraints (design/ui.md): no look-around, back-references, or possessive quantifiers (Scala Native); `^` matches at every position, so line-start constructs need a line-start state; end-of-line states must be exact and small, since the editor re-colors until the state settles.
- Every language maps to the existing 15 `TokenKind`s, so one theme colors all of them.

## Design

Lane: Express for the code-languages PR (library data, tests, docs; no UI change). The markup/config PR also adds gallery samples, so it goes through a prototype card.

- **Two PRs, in order:**
  - PR A — Python, JavaScript/TypeScript, Java, Kotlin (library + tests + docs).
  - PR B — HTML, CSS, XML, TOML, ini, plus gallery samples for every new language in the `code-editor/languages` story (`ControlStories.scala`; `CodeView.scala`, which another session is editing, stays untouched).
- **Names and aliases** in `Language.builtIn`: `python` (`py`); `javascript` (`js`, `jsx`, `mjs`, `cjs`); `typescript` (`ts`, `tsx`, `mts`); `java`; `kotlin` (`kt`, `kts`); `html` (`htm`); `xml` (`svg`); `css`; `toml`; `ini` (`cfg`).
- **Multi-line constructs are states:** Python `"""`/`'''` strings (f-strings with `{...}` splices); JS template literals with nested `${...}`; block comments (nested in Kotlin, flat in Java and JS); Java and Kotlin `"""` text blocks (Kotlin with `$x`/`${...}`); HTML/XML comments, CDATA, and tags whose attributes span lines; TOML multi-line strings and arrays.
- **Single-line strings end with the line** (as Scala's `s"` does), so an unclosed quote while typing doesn't color the following lines.
- **Line-start constructs** use a line-start state, as YAML does: TOML/ini `[section]` headers.
- **HTML embeds** `<script>` as JavaScript and `<style>` as CSS. Unlike a Markdown fence, the closing tag can sit mid-line, so a wrapper cuts the line at `</script` or `</style` (case-insensitive): the inner language colors the text before it, HTML rules the rest. `<script>init()</script>` on one line works.
- **Token mapping:** definitions (`def`, `function`, `fun`) → Function; class/interface/type names and capitalized identifiers → Type; decorators and annotations → Tag; f-string and template splices → Variable delimiters with code inside; HTML/XML tag names → Tag, attribute names → Property, entities → Constant; CSS selectors → Tag/Type, properties → Property, `--vars` → Variable, at-rules → Keyword; TOML/ini keys → Property, headers → Tag.
- **JS/TS "basics":** one rule set for both names (TS keywords such as `interface`, `type`, `readonly` included); regex literals only right after `= ( , : [ ! & | ? ; { }` or `return`; JSX closing tags and tags after `(`, `=`, `return`, or `>` color as Tag. Text between JSX tags colors as code.
- **Line comments (Mod-/) and closing pairs:** `#` for Python and TOML; `;` for ini (`#` comments also color); `//` for JS/TS, Java, Kotlin; none for HTML, XML, CSS, since `lineComment` is a prefix and those have only block comments (block toggling is out of scope). Quotes: Python `"` `'`; JS/TS `"` `'` `` ` ``; Java and Kotlin `"`; TOML `"` `'`; HTML/XML `"`; CSS `"` `'`.
- **Tests:** per-language `SyntaxHighlighterTest` cases on JVM, JS, and Native, covering keywords, strings, and each multi-line state's end state.
- **Docs:** the Languages table and alias list in `docs/dom/code-editor.md`; the custom-language example there and in the `Language` scaladoc uses `ini` today, so PR B renames both to a language Uni doesn't ship.

## Alternatives and Why Not?

- **One PR for all nine languages.** Simpler to track, but a ~1500-line diff is hard to review; two PRs keep each reviewable.
- **Regex literals and JSX text with full context tracking.** Needs the previous significant token in the state; the operator-prefix heuristic covers common code without it.
- **Separate JS and TS grammars.** TS is a superset for coloring; two copies would drift.
