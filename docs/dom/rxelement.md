---
description: Write reactive browser components in Scala.js with RxElement and uni-dom's type-checked HTML/SVG DSL, keyed lists, two-way form binding, and reactive wrappers over browser APIs.
---

# RxElement and HTML DSL

`RxElement` is uni-dom's component base, and the HTML and SVG DSL builds its markup. When an
[`Rx`](../rx/) value in the markup changes, uni-dom renders only that part of the DOM again. For
the dependency, see [Setup](./#setup).

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import scala.language.implicitConversions
```

## Components

### RxElement

Override `render` to return the markup. Add lifecycle hooks as needed. By default, they do
nothing:

| Hook | When |
|------|------|
| `def render: RxElement` | Returns the markup. Required |
| `beforeRender: Unit` | Before the first render |
| `onMount(node: Any): Unit` | Once per mount, after the element is attached to the DOM. `node` is the `dom.Node` |
| `beforeUnmount: Unit` | Before the element is detached |

```scala
class Panel extends RxElement:
  override def beforeRender: Unit  = println("about to render")
  override def onMount(node: Any): Unit = println("mounted")
  override def render: RxElement   = div(cls -> "panel", "content")
```

To nest components, embed one in another's markup:

```scala
class Inner extends RxElement:
  override def render: RxElement = span("inner")

class Outer extends RxElement:
  override def render: RxElement = div(Inner())
```

### RxComponent

`RxComponent` is a `trait` for a frame that wraps content from the caller. Override
`render(content: RxElement)`, and call it with `apply(content)`, or `apply()` for empty content:

```scala
object MainFrame extends RxComponent:
  override def render(content: RxElement): RxElement =
    div(cls -> "main-frame", content)

MainFrame(span("editor")).renderTo("app")   // chrome wraps "editor"
```

## HTML DSL

### Tags

HTML tags are values, such as `div`, `span`, `h1`, `p`, `a`, `ul`, `li`, `form`, `input`, and
`button`. Call a tag with children and attributes to build an element:

```scala
div(cls -> "container", id -> "main",
  h1("Title"),
  p("Some content"),
  a(href -> "/next", "Go next")
)
```

### Attributes

Write attributes as `name -> value` or `name(value)`:

```scala
input(tpe -> "email", placeholder -> "you@example.com", required)
div(data("user-id") -> "123", data("role") -> "admin")   // data-* attributes
```

A few attributes have other names, because the plain name is a tag or a Scala keyword:

| Attribute | HTML attribute |
|-----------|----------------|
| `cls` or `` `class` `` | `class` |
| `styleAttr` | `style`. `style` is the `<style>` tag and the CSS builder |
| `titleAttr` | `title`. `title` is the `<title>` tag |
| `tpe` or `` `type` `` | `type` |
| `forId` or `` `for` `` | `for` |

Use `+=` to append to an existing value, such as a class. Boolean attributes such as `disabled`,
`required`, `readonly`, and `hidden` work on their own, and also take a `Boolean` or
`Rx[Boolean]`. `false` removes the attribute. For any other boolean attribute, use
`HtmlTags.attr(name).boolean`:

```scala
import wvlet.uni.dom.HtmlTags

val busy = Rx.variable(false)

div(cls -> "base", cls += "highlighted")   // class="base highlighted"
button(disabled, "Can't click")
button(disabled -> busy, "Send")           // toggles with busy
video(HtmlTags.attr("playsinline").boolean)
```

### Events

An event handler is either a typed `E => U` or a no-argument `() => U`:

```scala
import org.scalajs.dom

button(onclick -> { () => println("clicked") }, "Click me")
input(oninput -> { (e: dom.Event) => handle(e) })
form(onsubmit -> { (e: dom.Event) => e.preventDefault() })
```

The DSL has mouse, keyboard, form, focus, clipboard, drag, touch, pointer, wheel, animation, and
media events.

### Inline styles and CSS

`style` builds typed CSS properties or the `<style>` tag. `styleAttr` takes a raw string:

```scala
div(style(style.display := "flex", style.gap := "8px", style.color := "blue"))  // typed properties
div(styleAttr -> "display:flex; gap:8px;")                    // raw string
head(style("body { margin: 0; }"))                            // <style> element
```

### Conditionals

`when` and `unless` include markup only when the condition holds:

```scala
div(
  when(isLoggedIn, span("Welcome back")),
  unless(items.isEmpty, ul(/* ... */))
)
```

### SVG

SVG tags and attributes come from the same import. Children of an `<svg>` get the SVG namespace:

```scala
svg(viewBox -> "0 0 100 100",
  circle(cx -> 50, cy -> 50, r -> 40, fill -> "blue")
)
```

## Reactivity

### Embedding Rx

Embed an `Rx[A]` or `RxVar[A]` anywhere a child is expected. When the value changes, uni-dom
renders only that section again:

```scala
class Counter extends RxElement:
  private val count = Rx.variable(0)
  override def render: RxElement =
    div(cls -> "counter",
      p(count.map(c => s"Count: ${c}")),
      button(onclick -> { () => count.update(_ + 1) }, "Increment")
    )
```

`Rx.variable(x)` creates an `RxVar`. Change it with `update(f)`, `set(v)`, or `:= v`. An `Rx`
also works as an attribute value:

```scala
val activeClass = Rx.variable("idle")
div(cls -> activeClass, "status")   // class updates when activeClass changes
```

### Lists that update item by item

`items.map(_.map(render))` rebuilds the whole list each time `items` changes, so every row loses
its DOM state, such as scroll position and focus. Use `each` with a key instead:

```scala
case class Message(id: String, text: String)
val messages = Rx.variable(Seq.empty[Message])

ul(messages.each(_.id)(m => li(m.text)))
```

On each update, `each` renders only items with a new key, and removes items whose key is gone.
Items that stay keep their DOM nodes. An item whose value changes under the same key renders
again. Keys must be unique.

When a row has state that must survive a change to its value, such as an animation that plays
once, use `eachRx`. Each key renders once, with its first value and an `Rx` of its later values:

```scala
ul(messages.eachRx(_.id)((first, current) => li(current.map(_.text))))
```

When the key leaves the list, uni-dom removes the item and completes its `Rx`.

### Two-way form binding

Bind an `RxVar` to a form control. Edits update the variable, and changes to the variable update
the control:

```scala
val username = Rx.variable("")
input(tpe -> "text", value.bind(username))      // text input / textarea

val subscribed = Rx.variable(false)
input(tpe -> "checkbox", checked.bind(subscribed))
```

To update on the `change` event instead of on every keystroke, such as for `<select>`, use
`value.bindOnChange(v)`. An `oninput` or `onchange` handler on the same element still runs, after the
variable has the new value.

## Mounting and teardown

`renderTo` returns an `RxDomNode` with the target `dom.Node` and a `Cancelable`. When the
component goes away, call `cancel` to detach listeners and the `Rx` bindings:

```scala
val mounted = MyApp().renderTo("app")
// later:
mounted.cancelable.cancel
```

`RxDomNode` also has `outerHTML`, `innerHTML`, and `textContent`, for tests.

`wvlet.uni.dom.DomRenderer` has lower-level calls: `renderToNode`, `renderTo(node, ...)`,
`createNode`, and `renderToHtml(node)`, which returns the HTML of a DOM node.

## Browser integrations

`wvlet.uni.dom.all.*` has reactive wrappers over common browser APIs. Each one is an `object`
with `Rx` streams, helper nodes, or both:

| Module | What it does |
|--------|--------------|
| `Router` | Client-side routing over the History API: `Route`, `RouterInstance`, `outlet: Rx[A]`, `push`, `replace`, `link`, `isActive` |
| `Portal` | Render children into a different DOM subtree (`Portal.toBody`, `Portal.to(id)`) |
| `Clipboard` | Read and write the clipboard. `onCopy`, `onPaste`, `copyOnClick` |
| `DragDrop` | Drag and drop: `draggable`, `dropZone`, `fileDropZone`, `state: Rx[DragState]` |
| `Geolocation` | `getCurrentPosition`, `watch` → `position: Rx[Option[GeoPosition]]` |
| `Storage` | Reactive `localStorage` and `sessionStorage`. `Storage.local[A](key, default)` returns a `StorageVar`, which works like an `RxVar` |
| `MediaQuery` | `MediaQuery.matches(query)` → `.rx: Rx[Boolean]` for responsive layouts |
| `Focus` | Focus tracking with `active: Rx[Option[Element]]`, focus traps, and autofocus on mount |
| `Keyboard` | Global and scoped shortcuts, such as `Keyboard.bind("ctrl+s", () => save())`. `onEnter` handles Enter in text fields |
| `PointerDrag`, `PaneResize` | Pointer drags, and resize handles for split panes and sidebars |
| `ClickOutside` | Detect clicks outside an element. `hide(visible)` closes menus and popovers |
| `NetworkStatus` | `online` and `offline` as `Rx[Boolean]` |
| `WindowScroll`, `WindowDimensions`, `WindowVisibility` | The window's scroll position, size, and tab visibility |
| `AnimationFrame` | `requestAnimationFrame` loops: `loop`, `once`, `fixedStep`, `timed` |
| `Transition` | Enter and leave CSS transitions: `fade(visible)(...)`, `slide(visible)(...)` |
| `Validate` | Form validation: `required`, `minLength`, `pattern`, `email`, and field and form state |
| `DomRef` | Element handles: `current: Option[E]`, `focus()`, `getBoundingClientRect()` |
| `DomObservers` | `IntersectionObserver` and `ResizeObserver` bindings, such as lazy loading and element size as an `RxVar` |

An integration that attaches global listeners returns a `Cancelable` or has a `stop()`. Call it
during teardown. `Router` is the exception: it listens for as long as the page lives.

### Persisting values with Storage

`Storage.local` and `Storage.session` store `String`, `Int`, `Long`, `Double`, and `Boolean`
values. For an enum whose cases take no parameters, add `derives StorageCodec`. It stores each
value by its case name:

```scala
import wvlet.uni.dom.all.*

enum Theme derives StorageCodec:
  case System, Light, Dark

val theme = Storage.local("theme", Theme.System)
theme := Theme.Dark // stored as "Dark"
```

A stored name that matches no case reads as the default value. For other types, write a
`given StorageCodec[A]` with `encode` and `decode`.

### Enter in text fields

`Keyboard.onEnter` runs on plain Enter, and leaves Shift+Enter to the textarea as a newline. It
also skips the Enter that confirms an IME conversion, so users who type Japanese, Chinese, or
Korean can pick a candidate without sending the message:

```scala
val draft = Rx.variable("")
textarea(value.bind(draft), Keyboard.onEnter(() => send(draft.get)))
```

Shortcuts from `Keyboard.bind` and `Keyboard.scoped` never fire during IME composition either.
In your own `onkeydown` handler, check `Keyboard.isComposing(e)`.

### Resizable panes

`PaneResize` turns any element into a resize handle. A drag changes a size `RxVar` within a
`SizeRange`, and a double-click restores the default. It adds `role="separator"` and
`aria-orientation`. The handle's look and position stay in your markup:

```scala
val width  = Rx.variable(272)
val resize = PaneResize(width, SizeRange(min = 208, default = 272, max = 480), ResizeDirection.Right)

aside(
  cls       -> "relative",
  styleAttr -> width.map(w => s"width: ${w}px"),
  div(
    cls       -> "absolute inset-y-0 right-0 w-2 cursor-col-resize touch-none",
    ariaLabel -> "Resize sidebar",
    resize.bind
  ),
  sidebarContent
)
```

`ResizeDirection` is the direction the pointer moves to make the pane larger. Use `Right` for a
left sidebar, `Left` for a right-hand dock, and `Up` or `Down` for vertical splits.
`resize.dragging` is an `Rx[Boolean]`, for example to turn off a width transition during the
drag. Escape during a drag restores the size. The size always stays within its range.

For other drags, such as sliders or movable cards, use `PointerDrag(onMove = (dx, dy) => ...)`.
It reports the distance from the start point. To cancel on Escape, pass
`onCancel = Some(e => ...)`, and put back what the drag changed. `onCancel` runs instead of
`onEnd`. On an element that also scrolls by touch, pass `hold = Some(_.pointerType == "touch")`, so
a swipe scrolls and a long press drags.
