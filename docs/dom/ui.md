---
description: uni-ui's components for Scala.js apps, with controls, overlays, virtualized collections, and a dock, plus ARIA, keyboard handling, and styling by CSS variables.
---

# Component catalog

`uni-ui` is a set of ready-made components for [RxElement](./rxelement) apps on Scala.js. It has
controls, overlays, virtualized collections, layout panes, and a dock. The same components work in
a browser and in an [Electron](../http/electron) app. To add the artifact and load `uni-ui.css`, see
[Setup](./#setup).

Components keep their behavior and their look apart. Scala code sets ARIA roles, focus, keyboard
handling, `data-state` attributes, and a `data-slot` name on the main parts. `uni-ui.css` styles those
with `--uni-*` CSS variables. To restyle a component, set variables instead of changing Scala code.

To build a widget that uni-ui doesn't have, start from the [behaviors](./behaviors) that the
components use, such as keyboard navigation, typeahead, and selection.

## Conventions

Each component is an `RxElement` that takes the `Rx` values it reads. Options are `withXXX` methods.
Most components take one parameter list of the arguments they need. Name the functions, triggers, and
multi-value arguments at the call site, such as `key = _.id`, `render = ...`, and `trigger = ...`.
An argument that holds several values, such as menu entries or dialog content, is a `Seq`:
`entries = Seq(...)`. Pass extra attributes as modifiers, and use `cls +=` to keep the component's
own classes.

- **You own the state.** Components write user input into the `RxVar` values you pass them.
  [`onChange`](./changes) sees each change first and can cancel it.
- **Accessible by default.** Components set ARIA roles and keyboard handling from the WAI-ARIA
  Authoring Practices, and mirror ArrowLeft and ArrowRight in right-to-left layouts. They pass
  [`checkPattern`](./testing#checking-aria-patterns).
- **Readable by agents.** [`UiAgent`](./agents) lets an AI agent read and operate the components on
  screen.

## The components

| Page | Components |
|------|------------|
| [Controls](./controls) | `Button`, `IconButton`, `Input`, `Textarea`, `Field`, `Checkbox`, `Switch`, `RadioGroup`, `Slider`, `NumberInput`, `Combobox`, `TabList`/`TabPanel`, `Badge`, `Kbd` |
| [Code Editor](./code-editor) | `CodeEditor`, `LineMarker`, and syntax rules in `wvlet.uni.text.syntax` |
| [Overlays](./overlays) | `Popover`, `Tooltip`, `Menu`, `ContextMenu`, `Dialog`, `AlertDialog`, `Select`, `Toaster` |
| [Collections](./collections) | `VirtualList`, `Tree`, `DataTable`, `CommandPalette`, multi-select, and reordering |
| [Layout & Dock](./layout) | `Stack`, `Grid`, `GridItem`, `Separator`, `FoldablePane`, `Splitter`, `ScrollArea`, `StatusBar`, `Dock` |

The [gallery](/gallery/index.html){target="_self"} runs each of these components live, next to
the code that renders it. See [Gallery](./gallery) for how it works.

[`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness) builds a full
workspace app with these components and Tailwind CSS.
