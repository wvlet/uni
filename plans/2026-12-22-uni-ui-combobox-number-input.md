# Add Combobox and NumberInput to uni-ui

## Goals

- Let a person pick from a list too long for `Select`, such as time zones, tables, or users, by typing part of the name.
- Let the list come from a server as the person types.
- Let an app ask for an exact number, with a range and a step, and get a number back instead of text to parse.

## Background

- This is the second step of `plans/2026-12-22-uni-ui-form-controls.md`, which compares uni-ui with [UI SDK](https://ui-sdk.dev/). The form controls merged in #1368.
- `Select` finds an option only by its first letters, and it needs the whole list up front.
- `CommandPalette` already has most of what a searchable list needs: fuzzy matching, highlighted letters, keyboard moves, and the `Combobox` ARIA check. It runs commands in a dialog, so it can't hold a form value.
- For numbers, an app has two choices today. `Slider` is imprecise over a wide range. `Input.withType("number")` binds text, so the app parses it, and the browser reports an empty string for text it can't read.
- UI SDK's change notes list the bugs it hit with these two controls. The decisions below cover the ones that apply here: text composed with an input method, a list that loses its filter while closing, a label click that opens the list, and floating-point noise in steps.

## Design

Lane: Standard — new public API, CSS class names, and agent actions.

**User flow: `Combobox`**
- An app author writes `Combobox(zone, options = zones, optionLabel = _.name)`, usually inside a `Field`.
- A person clicks the field, types, or presses Up or Down. The list opens under it.
- Until they edit the text, the list shows every option, with the chosen one highlighted and in view. The field's text is selected, so typing replaces it.
- Once they type, the best matches come first, with the matched letters marked and the first one highlighted.
- Up and Down move, and Enter or a click chooses. The field then shows the chosen option's label.
- Escape, or leaving the field, closes the list and puts the chosen label back, so half-typed text never stays.
- Deleting all the text and leaving the field clears the choice.
- With no match, the list says so.

**User flow: `NumberInput`**
- An app author writes `NumberInput(replicas).withRange(1, 20)`.
- A person types a number, presses Up or Down, or clicks or holds the − and + buttons.
- The variable changes on Enter, on leaving the field, or on a step, not on every key. Typing "15" with a minimum of 10 therefore never passes through 1.
- A typed number outside the range moves to the nearest limit. Text that isn't a number goes back to the last number.
- Passing through the field without editing it never changes the number, even one with more decimals than it shows.

**Decisions: `Combobox`**
- **It binds an `RxVar[Option[A]]`,** because a search field can be empty. `Select` keeps its plain `RxVar[A]`.
- **It chooses only from the list.** Free text is a different control (`Autocomplete`, later).
- **Server search:** `Combobox.search(zone, optionLabel = _.name)(text => api.findZones(text))`, where the function returns an `Rx[Seq[A]]`. It waits for a short pause in typing, and opening the field searches for empty text. A row says that a search is running.
- **Old results can't be chosen.** The last results stay in view, faded, while new ones load. Enter then waits for the new list instead of picking an old row. Late answers to old text are dropped. After a failed search the list shows a message, and Enter or reopening tries again.
- **Matching** is the palette's fuzzy match, and `withFilter` replaces it. The list shows at most 100 options and then says to keep typing.
- **Clicking the `Field` label** focuses the field without opening the list, as UI SDK does.
- **A closing list keeps its rows** until it is gone, so it doesn't flash every option.
- **Input methods:** the filter waits until composed text, such as Japanese, is committed.
- **Shared code:** the palette's matching and highlighting move to one place that both use. The palette keeps its behavior and its CSS class names.
- **Agents** get `search`, `select` with an option's label, and `clear`. Every `Combobox` has `search`, because a snapshot lists only the first 100 options. For a server search, the action finishes when the results are in, and `select` is refused while they load.

**Decisions: `NumberInput`**
- **It binds an `RxVar[Double]`,** as `Slider` does, and emptying the field puts the last number back. `NumberInput.optional` binds an `RxVar[Option[Double]]`, where an empty field means `None`.
- **It is a text field with the `spinbutton` role,** not `<input type="number">`, so the control can see and reject bad text. Phones show the number keyboard when the minimum is 0 or more; otherwise they show the full one, since the iPhone number keyboard has no minus key.
- **It reads and shows numbers in the browser's language.** In German, "1,5" is one and a half. In English, "1,500" is fifteen hundred. Full-width digits work too.
- **Steps are exact:** 0.1 + 0.2 gives 0.3. Shift+Up and Page Up move by ten steps. A typed number doesn't have to be on a step.
- **No limits by default.** With `withRange`, Home and End go to the limits; without it, they move the caret as in any text field.
- **Holding a button or an arrow key repeats,** and one hold is one undo entry. `UiHistory` merges only drags today, so it gains this case.
- `withDecimals(2)` sets how many decimals show, and `withUnit("GB")` shows a unit beside the number.
- **The mouse wheel does nothing,** so scrolling a page can't change a value.
- **Agents** get `setValue`, as on `Slider`, and `clear` on `NumberInput.optional`.

**Both**
- `onChange` with `cancel()`, undo, `Field`, `withInvalid`, and `withDisabled` work as on the other controls.
- `checkPattern` gains a `SpinButton` pattern.
- Each ships with a gallery page, docs, the `uni` skill entry, and tests for keyboard, ARIA, a canceled change, input methods, and agent actions.

**Not in this PR:** choosing several options (chips), creating a new option, grouped options, showing thousands separators or currency formats, and dragging a label to change a number.

## Alternatives and Why Not?

- **Add a search box to `Select`.** Its button and list take focus differently, so one component would hold two keyboard models.
- **Use `<datalist>`.** Little code, but the list can't be styled, matched fuzzily, or tied to values.
- **Use `<input type="number">` for `NumberInput`.** It hides what was typed when that isn't a number, and the wheel changes the value in some browsers.
- **Change the number on every key.** The range would fight the person typing, and each digit would be an undo entry.
- **Two PRs.** They share little code, but the user asked for them as one step, and `NumberInput` is small.
