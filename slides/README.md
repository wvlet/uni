# Slides

Source of the slide decks on the docs site. Each deck is one Markdown file built by [treasure-deck](https://www.npmjs.com/package/@treasure-ai/treasure-deck) into a single self-contained HTML page.

| Deck | Source | Published page |
|------|--------|----------------|
| Uni: One Scala 3 library for the whole stack | [`uni-for-engineers/`](uni-for-engineers/) | [`docs/public/slides/uni-for-engineers.html`](../docs/public/slides/uni-for-engineers.html), embedded in the [Introduction](../docs/guide/index.md) |

`themes/uni/` is the deck theme: Uni's teal and silver, the mane ribbons, and the logo.

## Update a deck

The docs build doesn't build the decks: treasure-deck is not open source, and Mermaid diagrams need Chrome to render. Rebuild locally and commit the page with the source:

```bash
cd slides
npx @treasure-ai/treasure-deck check uni-for-engineers
npx @treasure-ai/treasure-deck build uni-for-engineers/uni-for-engineers.md -o ../docs/public/slides/uni-for-engineers.html
```

`deck editor uni-for-engineers` opens a live preview while editing. Facts on the slides come from the docs and the PRs named in each slide's speaker notes; keep them in sync when the code changes.
