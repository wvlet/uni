---
description: "Build your own accessible Scala.js widgets from the interaction logic that uni-ui components use: roving focus, typeahead, selection, reordering, stick-to-bottom scrolling, and announcements."
---

# Behaviors

A behavior is one piece of interaction logic, such as arrow-key navigation, a typeahead search, or
keeping a chat scrolled to its newest message. Each one does one job, separate from any markup
or styling. The [uni-ui components](./ui) are built from them. Use them from `wvlet.uni.ui.base`
to build widgets that uni-ui doesn't have. A new widget then handles the keyboard, focus, and
screen readers the same way as the built-in ones.

Most behaviors come in two parts:

- **A model** is plain Scala state and functions, such as `RovingFocus.nextIndex` or
  `InputHistory.previous`. It needs no DOM, so you can test it directly and reuse it in any
  component.
- **A binding** is a modifier that you put on an element, such as `stick.binding` or
  `history.keys(draft)`. It attaches listeners on mount and removes them on unmount.

A behavior that changes state your app owns, such as `Selection` or `InputHistory`, writes it as
the components do. Your `onChange` handler sees each change first, with its
[reason and source](./changes), and can cancel it.

```scala
import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import wvlet.uni.ui.base.*
import scala.language.implicitConversions
```

## Catalog

| Behavior | What it does | Used by |
|---|---|---|
| `RovingFocus` | Arrow keys, Home, and End within a group with one tab stop | Tabs, Menu, Select, Dock |
| `ListNavigation` | Arrow keys, PageUp/PageDown, Home, and End in a long list | VirtualList, DataTable, Tree |
| `Typeahead` | Typing the start of a label jumps to that item | Select, Menu, VirtualList, Tree |
| `Selection` | Multi-select: click, Ctrl/Cmd to toggle, Shift for a range | VirtualList, Tree, DataTable (`withMultiSelect`), your lists |
| `Reorder` | Drag an item, or press Alt+Arrow keys, to move it within a list | Dock tabs (keys), your lists |
| `FocusRecovery` | Keeps focus in a list when the focused item is removed | Dock tabs |
| `FocusTrap`, `FocusReturn` | Keep Tab inside a dialog, and restore focus when it closes | Dialog, Popover |
| `Dismiss` | Escape and outside presses close the topmost overlay only | all overlays |
| `Anchored` | Places a floating element next to its anchor and flips it to stay on screen | Popover, Tooltip, Menu |
| `Windowing` | Renders only the rows in view in a long list | VirtualList, DataTable |
| `StickToBottom` | Follows new content unless the reader scrolled up | chat threads, logs |
| `InputHistory` | ArrowUp and ArrowDown recall earlier entries, as in a terminal | chat composers |
| `Announce` | Reads a message to screen reader users through a live region | status updates |
| `Fuzzy` | Scores a query against a label, for command palettes | CommandPalette |
| `TreeModel`, `DockModel` | The pure state of a tree and of a dock layout | Tree, Dock |
| `TextDirection` | Mirrors ArrowLeft and ArrowRight in a right-to-left layout | Tabs, Tree, DataTable, Dock |

uni-dom has lower-level helpers that behaviors use: `Keyboard`, `PointerDrag`, `PaneResize`,
`DragDrop`, `Focus`, and `ClickOutside`.

## StickToBottom

`StickToBottom` keeps a chat thread or a log at its newest content while the reader is at the
end, and leaves it in place when the reader scrolls up. Put `stick.binding` on the scrolling
element. `atBottom` tells whether it is following, for example to show a "Jump to latest" button.

```scala
val stick    = StickToBottom()
val messages = Rx.variable(Seq.empty[String])

div(
  div(cls -> "thread", stick.binding, messages.map(_.map(m => p(m)))),
  button(
    hidden  -> stick.atBottom,
    onclick -> { () => stick.scrollToBottom(smooth = true) },
    "Jump to latest"
  )
)
```

When the reader sends a message, call `scrollToBottom()`, so the reader sees the reply even after
scrolling up.

## InputHistory

ArrowUp on the first line of a field brings back the previous entry. ArrowDown on the last line
goes forward, and past the newest entry it restores the draft. In the middle of multi-line text,
the arrows move the caret as usual.

```scala
val draft   = Rx.variable("")
val history = InputHistory(capacity = 100)

textarea(
  value.bind(draft),
  history.keys(draft),
  Keyboard.onEnter { () =>
    history.add(draft.get)
    send(draft.get)
    draft := ""
  }
)
```

`add` skips blank entries and a repeat of the newest one. A recall is a change to `draft` with the
`NavigationKey` reason. To watch or cancel it, pass an `onChange` handler as the second argument of
`keys`. To keep the history across sessions, save `history.entries` and pass them back as
`InputHistory(initial = saved)`.

## Typeahead

Keys typed in quick succession add up to one search, so "ca" finds "Cat" and not an item that
starts with "a". Typing the same letter again moves to the next item that starts with it. Keep one
`Typeahead` per widget, and call it from the widget's `keydown` handler:

```scala
val typeahead = Typeahead()
val labels    = Seq("Apple", "Cabbage", "Car", "Cat")
val active    = Rx.variable(-1)

ul(
  tabindex -> "0",
  onkeydown -> { (e: dom.KeyboardEvent) =>
    typeahead.onKey(e, labels, active.get).foreach { i =>
      e.preventDefault()
      active := i
    }
  },
  labels.map(li(_))
)
```

During a search, Space is part of the search, so "new york" finds "New York". If your widget
selects or activates on Space, check `typeahead.joinsSearch(e)` first, and send the Space to
`onKey` when it returns true.

## Selection

`Selection` handles multi-select over an ordered list of keys. A plain press selects one item,
Ctrl or Cmd toggles one, and Shift selects the range from the last item pressed. Ctrl+A or Cmd+A
selects all, and Escape clears. The selected keys are in your `RxVar`, and `onChange` sees each
change before it is written.

```scala
val files    = Seq("a.txt", "b.txt", "c.txt", "d.txt")
val selected = Rx.variable(Set.empty[String])
val selection = Selection(selected).onChange { d =>
  if d.source == ChangeSource.Agent then d.cancel()
}

ul(
  role     -> "listbox",
  tabindex -> "0",
  ariaMultiselectable -> "true",
  onkeydown -> { (e: dom.KeyboardEvent) => if selection.onKey(e, files) then e.preventDefault() },
  files.map { f =>
    li(
      role          -> "option",
      ariaSelected  -> selection.isSelected(f).map(_.toString),
      onclick       -> { (e: dom.MouseEvent) => selection.press(f, files, e) },
      f
    )
  }
)
```

`select`, `toggle`, `extendTo`, `selectAll`, and `clear` change the selection from code.

`VirtualList`, `Tree`, and `DataTable` use `Selection` through `.withMultiSelect(setVar)`. See
[Collections](./collections).

## Reorder

`Reorder` lets the user change the order of a list. Drag an item to move it, and press Escape to
cancel the drag. On a focused item, Alt+ArrowUp and Alt+ArrowDown move it one step, and Alt+Home
and Alt+End move it to either end. The order is in your `RxVar`. `onChange` sees each move and can
cancel it. Screen readers announce each move, such as "Moved Review to position 1 of 3".

```scala
val tasks   = Rx.variable(Seq("Write", "Review", "Ship"))
val reorder = Reorder(tasks).onChange { d =>
  if d.source == ChangeSource.Agent then d.cancel()
}

ul(
  tasks.each(identity) { t =>
    li(tabindex -> "0", reorder.item(t), Reorder.grip, t)
  }
)
```

- Put `reorder.item(k)` on each item. With `Reorder.grip`, or `Reorder.handle` on your own
  element, only that element starts a drag, so the rest of the item can hold fields or buttons.
- On a touch screen, a grip drags at once. An item without one drags after a long press, so swiping
  still scrolls. If the item has its own context menu, the long press opens the menu instead: add a
  grip there.
- Space, Enter, and letter keys are left alone, so `Selection` and `Typeahead` work on the same
  items.
- When the `RxVar` holds the items and not their keys, use `Reorder.by(items, label = _.title)(_.id)`.
  `VirtualList` and `DataTable` add one with `.withReorder(itemsVar)`. See
  [Collections](./collections).
- `Reorder(order, label = _.title)` names items in announcements. With
  `orientation = Orientation.Horizontal`, Alt+ArrowLeft and Alt+ArrowRight move items in a row.
- `reorder.withSelection(selected)` moves the selected items together as one block. Pass the same
  `RxVar` as a `Selection` or a list's `withMultiSelect`.
- To restyle the drag, select `[data-reorder-item][data-drop]` and `data-dragging="true"`.
- `reorder.moveTo(k, index)` and `reorder.moveAll(keys, index)` move items from code.

## FocusRecovery

When the focused item of a list is removed, for example by closing a tab or deleting a row, the
browser moves focus to the page, and a keyboard user loses their place. `FocusRecovery.within`
moves focus to the item that took its place, or else to the new last item, or else to the
container.

```scala
val todos = Rx.variable(Seq("Write docs", "Ship it"))

ul(
  tabindex -> "-1",
  FocusRecovery.within("li"),
  todos.map(_.map(t => li(tabindex -> "0", t)))
)
```

If your code already moves focus somewhere else, `FocusRecovery` leaves it there.

## Announce

Some changes are visible on screen but not to screen reader users, such as a finished reply, a
result count, or a lost connection. `Announce` reads a message aloud through a hidden live region
that the whole page shares.

```scala
Announce.prepare()                     // once, at startup
Announce.polite("Response complete")   // after the screen reader finishes what it is saying
Announce.assertive("Connection lost")  // right away; keep it for errors
```

Call `Announce.prepare()` once when the app starts. Without it, the first message is delayed. In
tests, find the regions by `data-slot="announcer"`.

## Right-to-left layouts

In a right-to-left layout, set by `dir="rtl"` or CSS `direction: rtl`, ArrowLeft and ArrowRight
swap, as the WAI-ARIA Authoring Practices require. Tabs, the Dock, Tree, DataTable, and `Reorder`
do this on their own.

- `TextDirection.mirrors(e)` is true for ArrowLeft or ArrowRight on a right-to-left target.
  `TextDirection.isRtl(el)` reads the direction of any element.
- `RovingFocus.nextIndex`, `TreeModel.onKey`, `DataTable.nextColumn`, and `Reorder.keyTarget` take
  `rtl = true` to mirror the horizontal keys. For your own key handling,
  `TextDirection.logicalKey(key, rtl)` returns the key that a left-to-right layout would read.
- `FoldablePane` and `Splitter` keep their grip on a fixed side, so their arrow keys follow the
  grip and not the reading direction.

```scala
def onKey(e: dom.KeyboardEvent, current: Int, count: Int): Option[Int] =
  RovingFocus.nextIndex(e.key, current, count, rtl = TextDirection.mirrors(e))
```

## Building your own

Write the model as plain Scala, and test it without a browser. Then add a binding. Use an
`OnMount` for observers and listeners that need the element, or an `EventListenerBinding` for one
event. Return everything you attach as a `Cancelable`, so uni-dom removes it on unmount:

```scala
def logScroll(label: String): DomNode = OnMount { el =>
  val listener: scala.scalajs.js.Function1[dom.Event, Unit] = _ => println(s"${label}: ${el.scrollTop}")
  el.addEventListener("scroll", listener)
  wvlet.uni.rx.Cancelable(() => el.removeEventListener("scroll", listener))
}
```
