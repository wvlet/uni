# Dock panels for agents and telemetry

## Goals

- An agent can arrange a Dock as a person can: move, split, float, and dock panels.
- An app can see how long people keep each Dock panel on screen.

## Background

- Agents and telemetry both read a component's binding. The Dock's binding offered only maximize and restore, and showed only the maximized panel.
- Telemetry promises that only tab labels are recorded by default, because other values can be what people typed or named.

## Design

- Lane: Standard. The goal run pre-approved the direction, and the design stays additive.
- The `dock` node lists its panels as items, the ones on screen selected. An agent names panels by title, never by a path in the layout, which changes with every move.
- `move` names a panel and the panel to put it after. `split` names a panel, a panel of the group to split, and a side. `float` and `dock` name one panel.
- Each action goes through `onChange` like a person's, so the app can refuse it and `UiHistory` can undo it. The agent policy can leave `dock` out.
- A move that can't be done is refused with the reason, instead of doing something close.
- View time per panel uses the existing `ui.view` event, with the panel's title as the value. Titles can be file names, so it needs `dock` in `valueKinds`.
- The layout JSON is no longer sent as a changed value: it is longer than the relay keeps, and panel times cover the question.

## Alternatives and Why Not?

- Let the agent write a whole layout: one action, but a mistake drops panels, and the schema costs far more tokens.
- Record view time by default with panel ids: ids are often file paths too.
