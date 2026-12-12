# CodeEditor: fill the essential gaps with Monaco

## Goals

- Users moving from Monaco in Wvlet's playground shouldn't miss everyday editing behaviour.
- Cover what Wvlet configures today plus what users notice at once; skip what a textarea can't do well.

## Background

- A survey of Wvlet's Monaco wrapper (`wvlet-ui/.../monaco/MonacoEditor.ts`) shows that almost every API it calls already exists in `CodeEditor`: completion, hover, markers, key bindings, auto-height, read-only, cursor and selection, focus, and `revealLine`.
- The one blocker for the switch is the Wvlet grammar and its colors. That work belongs in the Wvlet repo, ported to `RuleTokenizer` (PR 3 of the CodeEditor plan).
- `CodeEditor` is a `<textarea>` over a colored overlay. Anything drawn, such as a highlight, goes into the overlay, and the textarea keeps native IME, undo, and screen-reader support.
- Wvlet sets `renderLineHighlightOnlyWhenFocus`. That is the only Monaco visual it turns on that `CodeEditor` lacks.

## Design

Lane: Standard. These are new editor behaviours in `CodeEditor.scala`.

PR A: editing polish (one PR)
- **Current-line highlight while focused:** the overlay row at the caret gets a background from a new `--uni-code-line-highlight` token. It turns off while text is selected or the editor is unfocused, matching Wvlet's Monaco setting.
- **Bracket-match highlight:** when the caret is next to `(`, `[`, or `{`, that bracket and its partner get an outline. The search skips brackets inside String and Comment tokens and is capped at a few thousand characters, so typing stays fast.
- **Move and copy lines:** Alt-Up/Down moves the current line or selected lines, and Shift-Alt-Up/Down copies them, with Monaco's keys. Each is one undo step through the existing `replace`.
- **Wheel pass-through:** check that an auto-height editor with no inner overflow lets the page scroll, as Wvlet's `alwaysConsumeMouseWheel: false` does. Fix it if it doesn't.
- Docs (`docs/dom/code-editor.md` key table) and the new CSS token. The token's public name goes in `for-ai-agents.md`, as design/ui.md requires.

PR B: in-editor find and replace
- Mod-F opens a small find bar at the editor's top right, with a query field, a match count, and next and previous. Enter and Shift-Enter step through the matches, and Esc closes the bar and returns to the text.
- Matches are drawn in the overlay. The current match is selected in the textarea, so copy and typing work as usual.
- Replace is a second row, opened with Mod-H (Monaco's key on Windows and Linux) or Alt-Mod-F (macOS). It has Replace and Replace all; Replace all is one undo step.
- Plain-text, case-insensitive search by default, with a case toggle. No regex search in the first version.

Out of scope
- Multi-cursor: it doesn't fit a single textarea selection.
- Folding and the minimap: Wvlet turns both off.
- The Wvlet grammar and theme: these go in the Wvlet repo.

Tests: browser tests cover the line highlight, bracket pairs around strings, line move and copy with undo, and the find, step, and replace-all flow. There is also a gallery check in headless Chromium.

## Alternatives and Why Not?

- **Use the browser's page find (today's Mod-F):** it can't replace, and it finds text outside the editor too.
- **Replace the textarea with a contenteditable surface to get multi-cursor:** that would break native IME, undo, and accessibility, which are the reasons for the textarea design.
