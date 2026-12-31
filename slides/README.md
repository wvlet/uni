# Slides

Source of the slide decks on the docs site. Each deck is one Markdown file built by [treasure-deck](https://www.npmjs.com/package/@treasure-ai/treasure-deck) into a single self-contained HTML page.

| Deck | Source | Published page |
|------|--------|----------------|
| Uni: One Scala 3 library for the whole stack | [`uni-for-engineers/`](uni-for-engineers/) | [`docs/public/slides/uni-for-engineers.html`](../docs/public/slides/uni-for-engineers.html), embedded in the [Introduction](../docs/guide/index.md) |

`themes/uni/` is the deck theme: Uni's teal and silver, the mane ribbons, and the logo.

## Update a deck

The docs build doesn't build the decks: treasure-deck is not open source, and Mermaid diagrams need Chrome to render. Rebuild locally and commit the page with the source:

```bash
slides/build.sh uni-for-engineers
```

It checks the deck, builds the page, and adds the Open Graph and Twitter card tags for link previews: the title and `description` from the deck's frontmatter, and `docs/public/slides/<deck>-card.png` as the image (1280×640, a crop of the title slide). Recapture the card when the title slide changes.

CI runs `node slides/check.mjs`, which fails when a page was not built from the committed source.

The `scala` fences of a deck are compiled in CI, like those of the docs pages. Mark a fence that uses browser APIs `scala js`, and start each slide's code with `reset`, so that names of other slides don't clash. treasure-deck ignores these words. The imports of the slides are in `slideImports` and `slideJSImports` of `build.sbt`, and names that a slide doesn't define are stubs in [`docs/snippets`](../docs/snippets/README.md) and `docs/snippets-js`.

`deck editor uni-for-engineers` opens a live preview while editing. Facts on the slides come from the docs and the PRs named in each slide's speaker notes; keep them in sync when the code changes.
