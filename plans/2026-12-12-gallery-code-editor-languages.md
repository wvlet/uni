# Gallery: switch the CodeEditor story among languages

## Goals

- Show the built-in Scala, YAML, Markdown, and shell highlighting in the ui-gallery, so the Wvlet playground migration has a live reference.

## Design

Lane: UI — a new example on the existing CodeEditor gallery page; no library or `CodeEditor.scala` change.

- A "Languages" story: a `Select` of Markdown, Scala, YAML, and Shell above a `CodeEditor` with line numbers.
- Each language has its own sample and text, so edits stay when you switch back.
- Samples show the multi-line states: Markdown fences in bash and scala, a Scala interpolated string, a YAML block scalar and a quoted string across lines, and a shell `case` in `$(...)` plus a here-document.
