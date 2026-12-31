---
description: Test Scala.js UI components in a real browser with uni-test's DomTestSupport (mount, query, fireEvent, and wait for onMount), and check widgets against WAI-ARIA patterns with checkPattern.
---

# DOM testing

`uni-test` on Scala.js includes a component testing kit in `wvlet.uni.dom.testing`. It renders
a component into a real DOM, fires user events, and queries the result. Run the tests in headless
Chromium with the [sbt-uni-playwright plugin](../build/sbt-uni-playwright).

```scala
import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import scala.language.implicitConversions

class CounterTest extends DomTestSupport:
  test("clicking +1 increments the counter") {
    val count = Rx.variable(0)
    val m = mount(
      div(
        span(count.map(c => s"count=${c}")),
        button(onclick -> { () => count := count.get + 1 }, "+1")
      )
    )
    fireEvent.click(m.getByText("+1"))
    m.text shouldContain "count=1"
  }
```

`DomTestSupport` extends `UniTest`. After each test, it unmounts every element that `mount`
rendered. Outside `UniTest`, call `m.unmount()` yourself, or mix in `DomTestSession` and call
`cleanupMounted()`.

## Querying

`mount` returns a `Mounted` handle:

| Method | Returns |
|--------|---------|
| `get(css)` / `querySelector(css)` / `queryAll(css)` | The first match (or fail), `Option`, or all matches |
| `getByText(text)` / `queryByText(text)` / `queryAllByText(text)` | Elements whose trimmed text equals a `String` or matches a `Regex`. The deepest match wins |
| `getByTestId(id)` / `queryByTestId(id)` | Elements with `data-testid="id"` |
| `text` / `html` | The rendered `textContent` / `innerHTML` |

## Firing events

`fireEvent` dispatches bubbling, cancelable events, as real input does. It returns `false` if a
handler called `preventDefault()`:

| Kind | Methods |
|------|---------|
| Mouse | `click`, `dblclick`, `mouseDown`, `mouseUp`, `mouseMove`, `mouseOver`, `mouseOut`, `mouseEnter`, `mouseLeave`, `contextMenu`, with optional `clientX`, `clientY`, `button`, and `shiftKey`/`ctrlKey`/`altKey`/`metaKey` |
| Pointer | `pointerDown`, `pointerMove`, `pointerUp`, `pointerCancel`, `pointerOver`, `pointerOut`, `pointerEnter`, `pointerLeave`, with optional `clientX`, `clientY`, `pointerId`, `pointerType`, and `button` |
| Keyboard | `keyDown`, `keyUp`, `keyPress` with a `key`, optional `code`, modifier keys, and `isComposing` (a key pressed while an IME composition is open) |
| Form | `input(el, value)` and `change(el, value)` set the value first, `setChecked(el, checked)`, `submit` |
| Focus | `focus`, `blur` |
| Other | `custom(target, eventType)`, or `dispatch(target, event)` for an event you built |

Enter, leave, focus, and blur events don't bubble, as in the browser. To simulate a drag, send `pointerDown`
to the handle, and send `pointerMove` and `pointerUp` to the element that listens for them, often
`dom.window`:

```scala skip
fireEvent.pointerDown(m.get("[role=separator]"), clientX = 300)
fireEvent.pointerMove(dom.window, clientX = 350)
fireEvent.pointerUp(dom.window, clientX = 350)
```

## Waiting

`Rx` updates re-render synchronously, so assert right after `fireEvent`. Two cases need a wait.
For both, return the `Rx` from the test body:

- `onMount` runs a step after `mount` returns. `settle()` emits after those callbacks run:

  ```scala skip
  val m = mount(AutoFocusInput())
  settle().map { _ => dom.document.activeElement shouldBe m.get("input") }
  ```

- Values from browser events, such as `resize` or a media-query change, arrive later.
  `awaitValue(rx)(p)` emits the first value that satisfies `p`, or fails after `timeoutMillis`.

## Testing uni-ui components

uni-ui components render into a real DOM the same way:

```scala
import wvlet.uni.ui.*

class SendButtonTest extends DomTestSupport:
  test("send runs once per click") {
    var sent = 0
    val m    = mount(Button("Send").onClick(() => sent += 1))
    fireEvent.click(m.get("button"))
    sent shouldBe 1
  }
```

## Checking ARIA patterns

`checkPattern(root, pattern)` checks a widget against its
[WAI-ARIA Authoring Practices](https://www.w3.org/WAI/ARIA/apg/patterns/) pattern and emits the
violations it finds. uni-ui runs it on every component that implements a
pattern. Run it on your widgets too, including the ones built from the [behaviors](./behaviors).

```scala
import org.scalajs.dom
import wvlet.uni.test.empty

class MorePatternTest extends DomTestSupport:
  test("the More menu follows the menu pattern") {
    val open = Rx.variable(false)
    mount(Menu(open, trigger = Button("More"), entries = Seq(MenuItem("Rename"), MenuItem("Delete"))))
    open := true
    // An overlay focuses its first item in onMount, so settle before checking
    settle()
      .flatMap(_ => checkPattern(dom.document.querySelector("[role=menu]"), AriaPattern.Menu))
      .map(_ shouldBe empty)
  }
```

A failing check lists each violation on one line, with a rule id you can filter on:
`[menu/item-name] div[role=menuitem]: needs an accessible name (aria-label, aria-labelledby, or text)`.

- **Structure.** `checkPattern` checks roles, required states such as `aria-selected`, one focus
  model, an accessible name on every widget, and id references that point to an element in the
  document.
- **Keyboard.** `checkPattern` then presses the keys that the pattern requires, and checks where
  the focus or the active item went. These keys change state, so call `checkPattern` last. To
  check the structure only, pass `keyboard = false`.

| Pattern | Pass | uni-ui component |
|---------|------|------------------|
| `Tabs` | the `tablist` or an element containing it | `TabList` with `TabPanel`, `Dock` |
| `Menu` | the open `menu` | `Menu`, `ContextMenu` |
| `MenuButton` | the closed trigger (it opens and closes the menu) | `Menu` |
| `Listbox` | the `listbox` | `Select` (open), `VirtualList` |
| `Combobox` | the `combobox` input | `Combobox`, `CommandPalette` |
| `Dialog` / `AlertDialog` | the open dialog | `Dialog`, `AlertDialog`, `CommandPalette` |
| `Tree` | the `tree` | `Tree` |
| `Grid` | the `grid` | `DataTable` |
| `Tooltip` | the shown `tooltip` | `Tooltip` |
| `RadioGroup` | the `radiogroup` | `RadioGroup` |
| `Slider` | the `slider` or `<input type="range">` | `Slider` |
| `SpinButton` | the `spinbutton` or `<input type="number">` | `NumberInput` |

The browser handles the keys of native radio buttons, range inputs, and number inputs, and it
ignores simulated key presses. For those, `checkPattern` checks the structure only.
