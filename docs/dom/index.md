---
description: Build browser and desktop UIs in Scala.js with uni-dom (reactive HTML components driven by Rx) and uni-ui (ready-made, accessible components styled by one CSS file).
---

# Web UI

Uni builds browser UIs in Scala.js with two modules:

- **uni-dom** (`wvlet.uni.dom`) is a reactive DOM toolkit. Components are plain Scala classes, and
  the HTML and SVG DSL is type-checked. When an [`Rx`](../rx/) value in the markup changes, uni-dom
  updates the affected DOM in place. It uses no virtual DOM and no template language.
- **uni-ui** (`wvlet.uni.ui`) has ready-made components built on uni-dom, such as buttons, text
  fields, tabs, overlays, virtualized lists, trees, tables, and a dock. One CSS file, `uni-ui.css`,
  styles them with light and dark themes.

Both modules are in the `uni` artifact.

The same code runs in a browser and in an [Electron](../http/electron) desktop app.

::: warning Scala.js only
These modules target the browser and have no JVM or Scala Native counterpart.
:::

## Setup

::: tip Quick start
The gallery's [Get started](/gallery/index.html#/start){target="_self"} page shows the whole setup:
the build files, the stylesheet, the imports, a first app, and how to run it.
:::

Add `uni` to a Scala.js project. It includes uni-dom and the uni-ui components:

```scala sbt
libraryDependencies += "org.wvlet.uni" %% "uni" % "<version>"
```

Every example in these pages assumes these imports. The `given` import lets you embed `String`,
`Int`, `Rx`, `Seq`, and `Option` values as children and attribute values. Scala 3 requires
`implicitConversions` for those conversions. If you use uni-dom alone, drop `wvlet.uni.ui.*`.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions
```

### Loading uni-ui.css

Load `uni-ui.css` once. The jar has it at `wvlet/uni/ui/uni-ui.css`. The
[sbt-uni plugin](../build/sbt-uni#uni-ui-stylesheet) copies it out of the jar on every compile, so
the file matches the Uni version that your app links:

```scala sbt
// project/plugins.sbt
addSbtPlugin("org.wvlet.uni" % "sbt-uni" % "<version>")

// build.sbt
lazy val app = project
  .enablePlugins(ScalaJSPlugin, UniPlugin)
  .settings(uniUiCssFile := baseDirectory.value / "web" / "uni-ui.css")
```

With Vite and `@scala-js/vite-plugin-scalajs`, `vite dev` and `vite build` compile the Scala.js
project, so the copy stays current. Import it from your app's stylesheet:

```css
@import './uni-ui.css';
```

Every rule is in the `uni` cascade layer, so unlayered app CSS overrides it. If your app uses
other layers, declare their order once, before any import. With Tailwind CSS v4:

```css
@layer theme, base, uni, components, utilities;
@import 'tailwindcss';
@import './uni-ui.css';
```

Tailwind utilities then win over uni-ui's rules, so `Button("Save")(cls += "w-full")` works.

## Hello world

Extend `RxElement` and implement `def render`. Then mount it with the `renderTo` extension:

```scala
class Hello extends RxElement:
  override def render: RxElement = div("Hello, World!")

Hello().renderTo("app")   // mounts into <div id="app"> (created if absent)
```

`renderTo(nodeId)` returns an [`RxDomNode`](./rxelement#mounting-and-teardown). If no element
with that id exists, it creates a `<div id=nodeId>` and appends it to
`document.body`.

uni-ui components are `RxElement` instances too, so they mix with plain HTML tags. A component
takes the `Rx` values it reads, and writes user input back into them:

```scala
class Greeter extends RxElement:
  private val name = Rx.variable("")
  override def render: RxElement =
    div(
      Input(name).withLabel("Name").withPlaceholder("Your name"),
      p(name.map(n => s"Hello, ${if n.isEmpty then "World" else n}!"))
    )

Greeter().renderTo("app")
```

## Where to go next

| Page | What it covers |
|------|----------------|
| [RxElement & HTML DSL](./rxelement) | Components, tags and attributes, embedding `Rx`, keyed lists, form binding, mounting, and browser integrations (`Router`, `Storage`, `Keyboard`, ...) |
| [Components](./ui) | uni-ui's conventions, and the [controls](./controls), [overlays](./overlays), [collections](./collections), and [layout and dock](./layout) pages |
| [Behaviors](./behaviors) | The interaction logic the components are made of, for building your own widgets |
| [Changes & Parts](./changes) | `onChange` on every component, `ChangeSource` and `ChangeCause`, and `data-slot` part names |
| [Agents](./agents) | `UiAgent`: let an AI agent read and operate the screen, over MCP or WebMCP |
| [Theming](./theming) | Light and dark schemes and the `--uni-*` CSS variables |
| [DOM Testing](./testing) | `DomTestSupport`, `fireEvent`, and WAI-ARIA pattern checks with `checkPattern` |

## Desktop apps

The same views run in [Electron](../http/electron). The renderer is a Scala.js app built with these
modules, and it calls the main process through typed RPC. The
[Electron tutorial](../http/electron-tutorial) builds an app step by step.
[`examples/uni-harness`](https://github.com/wvlet/uni/tree/main/examples/uni-harness) is a full
workspace app made with uni-ui and Tailwind CSS.
