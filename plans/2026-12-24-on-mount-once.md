# Run onMount once per mount for nested uni-dom components

## Goals

- A component's `onMount` runs once each time it is mounted, whatever renders it, so what it creates there is released by its one `beforeUnmount`.

## Background

- A component whose `render` returns another component shares one element with it. The renderer re-inserts the element at each level to report it to that level's `MutationObserver`, so the innermost of n levels sees n records and ran `onMount` n times.
- Moving an element before the observer reports (a keyed list that reorders in the same task) adds records too.
- `ListCore` leaked a `ResizeObserver` per list this way, and PR 1528 guarded it there. Other components leak listeners or subscriptions in the same way.

## Design

Lane: Express. A bug fix with a confirmed diagnosis, pre-approved for this goal run.

- The observer reports to the component once, however many records it gets, and stops observing before it calls `onMount`.
- Each render has its own observer, so a real remount still runs `onMount` again. An element unmounted before the report still gets none.
- `ListCore` drops its guard.

## Alternatives and Why Not?

- **Stop re-inserting the element at outer levels.** It needs another way to report the mount, which changes the timing of every component.
