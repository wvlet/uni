---
description: "uni-ui controls for Scala.js: buttons, text and number fields, searchable selects, checkboxes, switches, radio groups, sliders, form fields with labels and errors, tabs, badges, and key caps, bound to Rx variables."
---

# Controls

uni-ui has buttons, text and number fields, searchable selects, checkboxes, switches, radio groups,
sliders, form fields, tabs, badges, and key caps. Each control takes the `Rx` values it reads. Options are `withXXX` methods. See [Conventions](./ui#conventions).

```scala
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.ui.*
import scala.language.implicitConversions

val draft = Rx.variable("")
val busy  = Rx.variable(false)

div(
  Textarea(draft).withRows(4).withPlaceholder("Write a message"),
  Button("Send").primary.withDisabled(busy).onClick(() => send(draft.get)),
  IconButton("Close", closeIcon).onClick(() => close())
)
```

## Forms

`Field` puts a visible label, a hint, and an error message around one control, and connects them to
it for screen readers. You compute the error as an `Rx[Option[String]]`:

```scala
val email  = Rx.variable("")
val plan   = Rx.variable("Free")
val quota  = Rx.variable(20.0)
val digest = Rx.variable(true)
val agreed = Rx.variable(false)

div(
  Field("Email", Input(email))
    .withDescription("We only use it to sign you in")
    .withError(email.map(e => Option.when(e.nonEmpty && !e.contains("@"))("Enter an email address"))),
  Field("Plan", RadioGroup(plan, options = Seq("Free", "Team"), optionLabel = p => p)),
  Field("Storage", Slider(quota).withRange(0, 200).withStep(10).withValueText(v => s"${v} GB")),
  Switch(digest, label = "Weekly digest"),
  Checkbox(agreed, label = "I agree to the terms")
)
```

<UiGallery story="field/form" embed height="640px" />

- **Labels.** `Checkbox` and `Switch` show their label beside the box. `Input`, `Textarea`,
  `Select`, `Combobox`, `NumberInput`, `RadioGroup`, and `Slider` get their name from the `Field`
  around them, or from `.withLabel` when no label is visible.
- **Errors.** While `withError` holds a message, the control has `aria-invalid="true"` and the
  field has `data-invalid`. A control's own `.withInvalid` still works inside a field.
- **Nothing chosen yet.** To start a `RadioGroup` empty, use an `RxVar[Option[A]]` that holds
  `None`, with `Some` values as its options.
- **Refusing a change.** [`onChange`](./changes) sees each change first. After `cancel()`, the
  control shows its old value again.

## Numbers

`NumberInput` is a field for an exact number, bound to an `RxVar[Double]`. For a rough value in a
small range, use `Slider`.

```scala
val replicas = Rx.variable(3.0)
val limit    = Rx.variable(Option.empty[Double])

div(
  Field("Replicas", NumberInput(replicas).withRange(1, 20)),
  Field("Row limit", NumberInput.optional(limit).withMin(1).withPlaceholder("No limit"))
)
```

<UiGallery story="number-input/steps" embed height="400px" />

- **When it changes.** The variable changes on Enter, when the focus leaves the field, or on a
  step, not on every key. A typed number outside the range moves to the nearest limit. Text that
  isn't a number goes back to the last one.
- **Keys.** Up and Down move one step. Shift with them, PageUp, and PageDown move ten. Home and End
  go to the limits. Holding a key or a button repeats, and undoes as one change.
- **Language.** The field reads and shows numbers in the browser's language, so "1,5" is one and a
  half in German. Set another with `.withLanguage("de")`.
- **Empty fields.** `NumberInput.optional` binds an `RxVar[Option[Double]]`, where an empty field
  means `None`.

## Long lists

`Combobox` finds an option in a long list as the person types part of its label. It is bound to an
`RxVar[Option[A]]`: an emptied field means `None`. For a short list, use
[`Select`](./overlays) or `RadioGroup`.

```scala
val zone  = Rx.variable(Option.empty[String])
val zones = Seq("America/New_York", "Asia/Tokyo", "Europe/London")

Field("Time zone", Combobox(zone, options = zones, optionLabel = z => z.replace("_", " ")))
```

<UiGallery story="combobox/basic" embed height="520px" />

The options can also come from a server. `Combobox.search` calls your function with the text and
shows the options it returns, in that order:

```scala
val owner = Rx.variable(Option.empty[String])

// Such as an RPC call
def findPeople(text: String): Rx[Seq[String]] = Rx.single(Seq("Ada Lovelace", "Alan Turing"))

Field("Owner", Combobox.search(owner, optionLabel = (name: String) => name)(findPeople))
```

- **Search.** The function runs with an empty text when the list opens, and then after each short
  pause in typing. Answers to an old text are dropped. The rows of the last search stay in view
  until the new ones arrive, but can't be chosen.
- **Failures.** A failed search shows a message, and Enter tries again. Set the message with
  `.withFailedText`.
- **Leaving the field.** Escape, or leaving with half-typed text, puts the chosen label back. The
  value is always one of the options, or `None`.
- **Matching.** A listed `Combobox` uses the fuzzy match of [`CommandPalette`](./collections).
  Replace it with `.withFilter((text, options) => ...)`. The list shows 100 options at most; change
  that with `.withLimit(n)`.

## Buttons and tabs

The live buttons below show their source in the **Code** tab:

<UiGallery story="button/variants" embed height="400px" />

These tabs are bound to an enum:

<UiGallery story="tabs/basic" embed height="360px" />

| Component | What it does |
|-----------|--------------|
| `Button(content*)` | `<button type="button">`. Variants are `.primary`, `.ghost`, `.danger`, and `.small`. Set the state with `.withDisabled(rx)` and the action with `.onClick(f)` |
| `IconButton(label, icon)` | A square ghost button. `label` is its accessible name |
| `Input(text)` / `Textarea(text)` | Bound both ways to an `RxVar[String]`. Use `.withPlaceholder`, `.withLabel`, `.withInvalid(rx)` (sets `aria-invalid`), `.withDisabled`, and `.withReadOnly` (selectable but not editable, by people or agents) |
| `Field(label, control)` | A visible label for one control, with `.withDescription(hint)` and `.withError(rx)`. Works with uni-ui controls and plain `input`, `select`, and `textarea` elements |
| `Checkbox(checked, label = "...")` | Bound to an `RxVar[Boolean]`. `.withMixed(rx)` shows a dash, for a "select all" box. Also `.withInvalid` and `.withDisabled` |
| `Switch(on, label = "...")` | An on/off setting that applies at once, bound to an `RxVar[Boolean]` |
| `RadioGroup(selected, options = Seq(...), optionLabel = a => text)` | One choice among a few visible options, bound to an `RxVar[A]`. `.horizontal` puts them side by side |
| `Slider(number)` | Bound to an `RxVar[Double]`, from 0 to 100 in steps of 1. Set `.withRange(min, max)`, `.withStep(s)`, and `.withValueText(v => text)` for what screen readers read |
| `NumberInput(number)` | An exact number with − and + buttons, bound to an `RxVar[Double]`; `NumberInput.optional` takes an `RxVar[Option[Double]]`. Set `.withRange(min, max)`, `.withStep(s)`, `.withDecimals(n)`, and `.withUnit(text)` |
| `Combobox(selected, options = Seq(...), optionLabel = a => text)` | A searchable list bound to an `RxVar[Option[A]]`. `Combobox.search(selected, optionLabel = f)(text => rx)` gets its options from a server |
| `TabList(selected, label = "...", tabs = Seq(Tab(value, content*)))` | Tabs bound to an `RxVar[A]`. Arrow keys, Home, and End move the selection |
| `TabPanel(tabs, render = a => element)` | Renders the selected tab's content for the `TabList` `tabs`, linked to it with `aria-controls` and `aria-labelledby` |
| `Badge(content*)`, `Badge.dot(label)` | A count or a status dot. Set the color with `.withTone(BadgeTone.Accent)` |
| `Kbd(key)` | A key cap, `<kbd>` |
