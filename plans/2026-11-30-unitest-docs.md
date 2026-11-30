# UniTest docs: a section of its own

## Problem

`docs/core/unitest.md` is one 1,278-line page under `/core/`, although `uni-test` is a separate
artifact and now covers property testing, fuzzing, result comparison, and Design fixtures. Readers
can't see that from the sidebar ("Testing & Build"), and agents must load the whole page.

## Plan

PR 1 — structure, with the existing text moved as is:

- `/unitest/` (Quick Start), `assertions`, `organizing`, `fixtures`, `results`, `logs`, `property`,
  `fuzzing`, `async` (new text on Future and Rx tests), `running`
- A UniTest nav item and sidebar, which also links to the browser testing pages. Gallery moves
  under the UI nav item. The Modules nav item is highlighted on `/cloud/` and `/ai/` too.
- "Testing & Build" becomes "Testing" and "Build Tools" in the sidebar, `modules.md`, and the guide
- `/core/unitest` stays as a page of links. The browser forwards it and its old anchors
  (`oldAnchors.ts`); readers of the raw `.md` (installed plugin copies) follow the links.
- `docSnippets` compiles `docs/unitest/` with stubs per page

- `/unitest/` is a one-page Quick Start to share with someone new to Uni: it tests one plain-Scala
  program from the first assertion to a fuzz test that finds a bug, and needs only `uni-test`
- Every sidebar has a pinned link to the top of the documentation

PR 2 — a UniTest block on the home page.

## Verification

- Every line of the old page is in a new page, apart from deliberate edits
- `docSnippets/test`, `pnpm docs:build` (dead links), old anchors in a browser, `llms.txt` diff
