# Undo changes that a standalone behavior made

## Goals

- `UiHistory` can undo a change made by a behavior from `wvlet.uni.ui.base` that no component owns, such as a standalone `Reorder`.

## Background

- An undo asks the app's `onChange` handler, so the app can refuse it. The history found that handler through the component that owns the state.
- A behavior has a handler, but it isn't a component, so its changes were recorded and then reported as `unsupported`.

## Design

Lane: Express, a small fix without a new API.

- A record of a change that no component owned keeps the handler that saw the change. The undo asks that handler.
- If a component owns the state by the time of the undo, its handler is asked instead.
- Writes that an app makes to its own `Rx.variable` are still not recorded, and undo never overwrites them.
- `Tree` and `DataTable` now register `expanded` and `sort` as their own state. A sort is undone through the table, and reports `missing` once it unmounts. `expanded` is still not undone, as closing a row could hide rows that were selected since.
- Whether a component owns the state, and whether it is a secret, is read before the app's handler runs, as the handler may unmount the component.
