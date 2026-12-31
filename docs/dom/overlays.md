---
description: uni-ui overlays for Scala.js, with popovers, tooltips, menus, context menus, dialogs, selects, and toasts, plus focus handling, Escape stacking, and flip-and-shift placement.
---

# Overlays

Popovers, tooltips, menus, dialogs, selects, and toasts render at the end of `<body>`, so a pane's
`overflow: hidden` never clips them. A dialog or popover can render [in place](#in-place) instead.
A popover or menu takes the trigger element, and adds `aria-expanded`, `aria-controls`, and the
toggle to it.

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions
import wvlet.uni.ui.base.{Align, Side}

val filterOpen = Rx.variable(false)
val menuOpen   = Rx.variable(false)
val confirm    = Rx.variable(false)

div(
  Popover(filterOpen, trigger = Button("Filter"), content = Input(query).withLabel("Filter"))
    .withAlign(Align.End),
  Tooltip("Close dock", trigger = IconButton("Close dock", closeIcon)).withSide(Side.Left),
  Menu(
    menuOpen,
    trigger = IconButton("More", moreIcon),
    entries = Seq(
      MenuItem("Rename").onSelect(() => rename()),
      MenuSeparator,
      MenuItem("Delete").onSelect(() => confirm := true)
    )
  ),
  AlertDialog(confirm, title = "Delete this session?")
    .withDescription("Its messages can't be restored.")
    .withConfirmLabel("Delete")
    .danger
    .onConfirm(() => delete())
)
```

The live menu below shows its source in the **Code** tab:

<UiGallery story="menu/basic" embed height="380px" />

`content` takes one element or a `Seq` of them: `content = form` or `content = Seq(hint, form)`.

| Component | What it does |
|-----------|--------------|
| `Popover(open, trigger = element, content = element)` | A non-modal panel next to `trigger`. `.withSide`, `.withAlign`, `.withLabel` |
| `Tooltip(text, trigger = element)` | A text label that shows on hover and on keyboard focus. Set the hover delay with `.withDelay(ms)`. `text` can be an `Rx[String]` |
| `Menu(open, trigger = element, entries = Seq(...))` | A list of `MenuItem`s and `MenuSeparator`s. Items take `.onSelect`, `.withShortcut`, `.withDisabled`, and `.withChecked(rx)` |
| `ContextMenu(target, entries = Seq(...))` | A menu that opens at the pointer when `target` is right-clicked |
| `Dialog(open, content = element)` | A modal dialog with a backdrop. `.withTitle`, `.withDescription`, `.withActions(buttons*)`, `.noDismissOnBackdrop()` |
| `AlertDialog(open, title = "...")` | A confirm-or-cancel dialog. `.onConfirm`, `.onCancel`, `.withConfirmLabel`, `.danger` |
| `Select(selected, options = Seq(...), optionLabel = a => text)` | A button with a list of options, bound to an `RxVar[A]`. `options` can be an `Rx[Seq[A]]` |
| `Toaster()` | Mount one per app, then call `.info`, `.success`, or `.error` on it to show a message |

All overlays behave the same way:

- **Closing.** Escape, a press outside, or `open := false` closes an overlay. An
  `AlertDialog` stays open on a press outside. When overlays are nested, such as a menu inside a dialog, Escape closes only the top one. Closing a dialog also
  closes the overlays opened from inside it. A popover, menu, or dialog reports this to its
  `onChange` with reason `parent-close`.
- **Modal.** While a dialog is open, the rest of the page is `inert`. Pointers, the keyboard,
  screen readers, and [agents](./agents) reach only the dialog and the overlays opened from it.
  The `Toaster` region stays live. So does an element that is added to `<body>` after the dialog
  opened, such as a date picker's popup from another library.
- **Focus.** Opening a popover, menu, select, or dialog moves focus into it, and closing moves it
  back to where it was, usually the trigger. A tooltip or toast doesn't take focus. A
  dialog keeps Tab and Shift+Tab inside it and focuses the element with `autofocus` first. If the
  element that had focus is gone, focus moves to the element in its place, or else to the one before it.
- **Keyboard.** In menus and selects, the arrow keys, Home, End, and typed letters move between
  items. Enter or Space chooses one.
- **Placement.** An anchored overlay flips to the other side of its trigger when there is no room,
  and shifts to stay inside the window. `data-side` holds its final side. A long menu or select
  list that fits on neither side shrinks to the roomier one and scrolls.
- **Animation.** Overlays fade in on open and out on close. A closing overlay has
  `data-state="closed"`. To change the exit, style `.uni-popover[data-state='closed']` and the
  other overlay classes. With `animation: none` or `prefers-reduced-motion`, overlays unmount at
  once.

## In place

`.withInline(true)` renders a `Dialog`, `AlertDialog`, or `Popover` in place instead of at the
end of `<body>`. Use it for a dialog inside a panel, an app preview, a fixed corner widget, or a
test.

```scala
val renameOpen  = Rx.variable(false)
val sessionName = Rx.variable("")

div(
  styleAttr -> "position: relative",
  Button("Rename").onClick(() => renameOpen := true),
  Dialog(renameOpen, content = Input(sessionName).withLabel("Name"))
    .withTitle("Rename")
    .withInline(true)
)
```

Both dialogs here render in place:

<UiGallery story="dialog/basic" embed height="420px" />

- **Dialog.** The backdrop covers the nearest positioned ancestor, so give the panel
  `position: relative`. While the dialog is open, the rest of that panel is `inert`, and the rest
  of the page stays live. Escape closes the dialog only while focus is inside it.
- **Popover.** CSS places the panel under the trigger. `withSide` and `withAlign` don't apply. To
  move the panel, style `.uni-popover--inline`. Pane overflow can clip it.

To build your own overlay, use the shared pieces in `wvlet.uni.ui.base`: `Anchored.place` for
placement, `Dismiss` for the Escape and outside-press stack, `FocusTrap`, and `FocusReturn`.
