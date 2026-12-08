# Uni slides on the docs site

## Goals

- Show the "Uni: One Scala 3 library for the whole stack" slides on the Introduction page, so a new reader gets the whole tour in one place.
- Serve the slides from wvlet.org itself, not from a Google Apps Script page.

## Background

- The deck is one Markdown file built by treasure-deck into a single self-contained HTML page (about 3 MB, 59 slides). Its theme and images live next to it.
- A built page supports `?embed=1`: arrows, a slide counter, full screen, and a light/dark switch, for use in an `<iframe>`.
- The page also carries the deck's source, so `deck import` recovers the folder from it.
- treasure-deck is not open source: its license is the Treasure AI Labs Terms of Use. Uni is Apache-licensed, and its docs build today needs only VitePress (plus sbt for the UI gallery).
- Some slides use Mermaid diagrams, which `deck build` renders with Chrome.

## Design

Lane: Standard, because it decides what Uni's repository and docs build depend on.

- Reader flow: the Introduction page has an "Uni in slides" section under the opening tip. The slides page through in place, and a link opens them full screen in a new tab.
- The page is served at `/uni/slides/uni-for-engineers.html`, so the docs site needs no outside host.
- Recommended: commit the built HTML under `docs/public/slides/`. VitePress copies it as a static file, and the docs build stays as it is. To update the slides, rebuild the deck locally and commit the new HTML.
- The deck source stays in the author's workspace. The committed page carries it, so anyone can recover it with `deck import`.

## Alternatives and Why Not?

- Build the deck in CI from source committed to the repo: always in sync with the source, but it adds a proprietary tool and Chrome to an open-source project's docs build.
- Embed the Apps Script page: no file in the repo, but the site depends on a Google page outside the project.
