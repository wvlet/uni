# Home page: a UniTest block, and links in "What's inside"

## Goals

- Show UniTest on the home page (PR 2 of `2026-11-30-unitest-docs.md`), so people find it as a testing framework of its own.
- Let a reader go from any name in "What's inside" to the page that explains it.

## Background

- The page is `UniHome.vue`; `docs/index.md` has an llm-only Markdown copy, and `docs/guide/index.md` a third "What's inside" list.
- The Core card covers about half of the module pages, so its tags reach only a few of them.
- VitePress does not check links inside a Vue component, so they need a check in a browser.
- The fuzz syntax shown (`withSeeds`) is on main but not in the newest release (v2026.4.0).

## Design

- **Lane: UI.** One existing page, no logic and no always-gate area. The prototype card decides the design.
- Reader flow: a visitor scrolls past Web UI to UniTest, reads one sample per kind of test, and opens the Quick Start or the page of one kind. In "What's inside", every card name, tag, and named feature opens its page.
- The UniTest block sits between Web UI and "What's inside", with the same layout as the Web UI block.
- Five points (assertions, fixtures, async, property, fuzzing), each linked to its page, next to one code window with a tab per point, and a `build.sbt` window with the one Test-scope dependency.
- Samples are copied from the Quick Start, which docSnippets compiles. The async one needs `uni` for the HTTP client, and the text says so and names its platforms.
- The property and fuzzing samples show only the tests, not the functions with the bugs they find.
- The PR says that the fuzz syntax shown needs a release newer than v2026.4.0.
- "What's inside" goes from 6 cards to 9 (3 x 3): Core becomes Core, Data & Files, and Rx & Control Flow, and Testing & Build becomes Testing and Build Tools.
- Feature names in the descriptions become links, tags cover the remaining module pages, and each artifact links to its page.
- The llm-only copy and the guide list get the same groups.

## Alternatives and Why Not?

- Twelve cards, one per sidebar group: matches the sidebar exactly, but is long on a phone.
- Keep six cards and only add tags: Core would need more than 20 tags.
- All samples in one suite: they test unrelated things, so the suite reads as made up.

## Preferences learned

- Context: function names in the home page code samples. Chose: blue (#82aaff), then light blue (#b5e8f7). User found that neither fit the palette. Now: white on slightly dimmed code. Principle: do not add a hue close to one already used for another kind of token.
- Context: "What's inside" cards. Chose: RPC client generation under Build Tools. User chose: HTTP & RPC. Principle: list a feature where its user looks for it, not by the artifact that implements it.
