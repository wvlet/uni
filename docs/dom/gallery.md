---
description: A live gallery of uni-ui components for Scala.js, each shown next to the Scala code that renders it.
title: UI Gallery
image: /uni-gallery-1280x640.png
aside: false
---

# Gallery

**[Open the gallery](/gallery/index.html){target="_self"}** in a full window. A smaller copy is
embedded below.

The gallery opens on **Get started**, which sets up a Scala.js project with Uni and shows a first
app next to its code. Each uni-ui component then has a page with live examples next to their Scala
code, the component's parts, its API, and an accessibility check. The Rx group draws the events of
[Rx streams](../rx/) on a timeline as you click and type. To find a component, select it in the
sidebar, or press ⌘K (Ctrl+K) to search.

- **Examples.** Each card switches between **Preview**, **Code**, **Split**, and **Agent**. The
  **Agent** view shows what an AI agent sees. In the **Props** example of the Button and Input
  pages, change a control, and the preview and the code change together.
- **Code and preview.** Hover a line of code to outline what it creates. Turn on **Inspect** and
  hover the preview to find the line behind each part.
- **Events.** Under each card, the gallery lists every change that the components report through
  [`onChange`](./changes), with the key, the old and new value, the reason, and the source.
- **Parts.** The page lists the `data-slot` parts and the `data-state` values that the examples
  render. Use them to [style](./theming) the component.
- **API.** The page lists the component's options and methods from its doc comments.
- **Accessibility.** The gallery runs [`checkPattern`](./testing#checking-aria-patterns) on the
  live examples. Turn on keys to press the keys that the pattern requires too.

<UiGallery story="button" height="780px" />

The gallery is built with uni-ui. The sidebar is a `Tree` in a `FoldablePane`, the search is a
`CommandPalette`, and the theme switch is a `Menu` over `ColorScheme`.

## Add an example

Each example is one `inline def` between `// #region <page>/<example>` markers in
[`examples/ui-gallery`](https://github.com/wvlet/uni/tree/main/examples/ui-gallery):

```scala skip
// #region button/variants
inline def buttonVariants: RxElement =
  val clicks = Rx.variable(0)
  div(
    Button("Primary").primary.onClick(() => clicks.update(_ + 1)),
    p(clicks.map(n => s"Clicked ${n} times"))
  )
// #endregion
```

The build copies each block into the code panel, so the code you see is the code that runs. Keep
the `def` `inline`, so the gallery can link each part of the preview to its line. The code
panel shows a plain `def`. Each example assumes the imports from [Setup](./#setup).

## Run it locally

```bash
./sbt "~;exampleUiGallery/gallerySite;exampleSiteServer/uniRestart examples/ui-gallery/target/site"
# open http://localhost:8080
```

`gallerySite` stages the gallery in `examples/ui-gallery/target/site`, and `exampleSiteServer`
serves it. With `~`, sbt stages the site again on every edit.

The URL holds the gallery's state:

- `#/menu` opens a component's page, and `#/menu/checked` opens one of its examples.
- `?view=code` selects the view. The other views are `preview`, `split`, and `agent`.
- `?theme=dark` sets the color scheme.
- `?embed` shows only one example's card, for an iframe. The component pages embed examples with
  `<UiGallery story="menu/basic" embed height="380px" />`.
