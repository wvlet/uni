# Catch uni-ui up with Vercel's UI SDK, starting with form controls

## Goals

- Let an app build a settings page or a form from uni-ui alone. Today it has text fields, `Select`, and buttons, but no checkbox, switch, radio group, slider, or visible field label.
- Set an order for the rest of the gap, so each later PR is small and picks components that Uni apps need.

## Background

- "Vercel's UI library" here means [UI SDK](https://ui-sdk.dev/) (`vercel-labs/ui`, beta), which `plans/2026-11-13-ui-sdk-learnings.md` studied. This note compares against its main branch of 2026-12-22.
- The five steps proposed in that study are merged: agent-readable docs, `ChangeDetails`, public behaviors, ARIA pattern checks, and `UiAgent`. Undo history (`UiHistory`) followed.
- What is left is mostly components. UI SDK has 52 component folders. uni-ui is ahead in some areas UI SDK has no component for: `DataTable`, `Dock`, and `CodeEditor`.
- The largest gap is forms. Our own apps hand-write switches because uni-ui has none: two in the gallery and one on the uni-harness settings page.
- `Input.withLabel` sets only an `aria-label`. An app that wants a visible label, a hint, and an error message must connect them to the control by hand.

## Design

Lane: Standard — new public API, CSS class names, and agent actions.

**User flow (this PR)**
- An app author binds a control to an `RxVar`, as with `Input`: `Checkbox(agreed, label = "I agree")`, `Switch(notify, label = "Notifications")`, `RadioGroup(plan, options = plans, optionLabel = _.name)`, `Slider(volume)`.
- For a visible label, hint, or error above or below a control, they wrap it in `Field("Email", Input(email)).withDescription(...).withError(rx)`.
- A person uses the mouse, the keyboard, or a screen reader. The error appears under the control and is read out with it.
- `onChange` sees each change first; `cancel()` puts the control back to its old value.
- An AI agent reads and sets the same controls through `UiAgent`.

**Decisions**
- **Five components in this PR:** `Checkbox`, `Switch`, `RadioGroup`, `Slider`, `Field`.
- **Native inputs underneath**, styled with CSS. The browser then supplies keyboard handling and touch behavior.
- `Checkbox` can show a mixed state from an `Rx[Boolean]`, for a "select all" box. A click on it always writes a plain true or false.
- `Slider` has one thumb over a `Double` with a minimum, a maximum, and a step. One drag is one undo entry in `UiHistory`.
- **Labels:** the `label` of `Checkbox` and `Switch` is visible text beside the control. `RadioGroup` and `Slider` get their name from `Field`, or from `.withLabel` when nothing is visible, as `Input` and `Select` do today.
- `Field` connects its label, description, and error to the one control it holds: a uni-ui control or a plain `input`. It names a `RadioGroup` as a group. If the control has its own `withLabel`, that name wins, as in UI SDK.
- An error shown by `Field` also marks the control invalid (red border, `aria-invalid`). The control is invalid if either `Field` or its own `withInvalid` says so.
- `Field` shows errors that the app computes as `Rx`. It adds no validation rules of its own.
- The three hand-written switches in the gallery and uni-harness move to `Switch`.
- `checkPattern` gains a radio group and a slider pattern, so apps can check their own versions too. Checkbox and switch are single native inputs, so direct assertions cover them.
- Each component ships with a gallery page, docs, the `uni` skill entry, and tests for keyboard, ARIA, a canceled change, and agent actions.

**Order of later PRs**
1. `Combobox` (a searchable `Select`, with async options) and `NumberInput`.
2. `Accordion`/`Collapsible`, `Progress`/`Meter`, `SegmentedControl`, and `Toggle`.
3. An audit of UI SDK's focus and popup fixes since 2026-11-18, the last time we compared, against our overlays.
4. When an app needs one: `Drawer`, `DatePicker` (with calendar and date input), `FileInput`, `TokenInput`, `Autocomplete`, inline trigger menus (such as `@` mentions), `Toolbar`, `Menubar`, `HoverCard`, `Stepper`, `Pagination`, and `Avatar`.

**Already covered:** listbox by `VirtualList`, command by `CommandPalette`, resizable by `Splitter`, and password input mostly by `Input.withType("password")`.

**Not planned:** `Carousel`, `ImageCropper`, `Waterfall`, `ColorPicker`, `NavigationMenu`, `Rating`, `Timeline`, `OtpInput`, and framework adapters. They serve marketing sites, media apps, or consumer sign-up more than the tools Uni is used for.

## Alternatives and Why Not?

- **Add every missing component in one PR.** Too large to review, and several have no user yet.
- **Start with `Combobox`.** It is the most complex single control, but a form still can't be built without a checkbox and a label.
- **Build controls from `div`s with ARIA roles, as custom widgets.** Full control over the markup, but we would re-create what native inputs already do.
- **Add label, description, and error options to every control.** The same options repeated on each component, and a plain `input` would get none of it.
