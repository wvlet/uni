---
description: See and cancel every change a uni-ui component makes with onChange, tell a pointer, key, program, or AI agent apart with ChangeSource and ChangeCause, and target component parts by data-slot.
---

# Changes and parts

Components write user input into the `RxVar` values you pass them, such as `open`, `selected`, a
field's text, or a splitter's size. `onChange` sees each change before it is written. The handler
gets a `ChangeDetails` with the `key` that changes, the new `value`, the `previous` value, a
`reason`, and a `source`. To keep the old value, call `cancel()`:

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions

val region   = Rx.variable("tokyo")
val unsaved  = Rx.variable(true)
val settings = Rx.variable("general")

div(
  Select(region, options = Seq("tokyo", "oregon", "frankfurt"), optionLabel = s => s).onChange { d =>
    if d.source == ChangeSource.Agent && d.value == "frankfurt" then d.cancel()
  },
  TabList(settings, label = "Settings", tabs = Seq(Tab("general", "General"), Tab("billing", "Billing")))
    .onChange(d => if unsaved.get then d.cancel())
)
```

- **Reasons.** `ChangeReason` names the interaction, such as `Press`, `EscapeKey`,
  `OutsidePress`, `NavigationKey`, `Input`, `Drag`, and `Imperative` for calls such as
  `dock.open(id)`. To make your own, call `ChangeReason("voice-command")`.
- **Sources.** `ChangeSource` is `Pointer`, `Keyboard`, `Programmatic`, or `Agent`. A click that
  Enter or Space made on a button counts as `Keyboard`. `ChangeSource.withSource(ChangeSource.Agent) { ... }`
  marks every change inside the block. Use it to tell an AI agent apart from the user.
- **What is reported.** `onChange` sees only changes that the component makes. When you write
  `open := false` yourself, or a write leaves the value unchanged, nothing is reported.
- **Cancelled drags.** Escape during a drag on a `Splitter` or a `Dock` reports one more change,
  back to the value before the drag. If you cancel that change, the dragged value stays.
- **Text fields.** A cancelled edit restores the field. During an IME composition, `onChange`
  runs once, when the composition ends.
- **Callbacks.** `onClick`, `onSelect`, `onRun`, `onConfirm`, and `onCancel` take no
  `ChangeDetails`. Inside one, `ChangeCause.current` tells what triggered it:

```scala
Button("Delete").onClick { () =>
  if ChangeCause.current.source == ChangeSource.Keyboard then println("pressed with a key")
}
```

## Parts

The root and the main parts of a component have a `data-slot` attribute, a stable name for CSS,
tests, and tools. The root has the component's name, such as `button`, `menu`, or `data-table`.
Its parts add a suffix, such as `menu-item`, `dialog-title`, `dock-tab`, and `select-option`.

```css
[data-slot='menu-item'][aria-disabled='true'] { opacity: 0.4; }
```
