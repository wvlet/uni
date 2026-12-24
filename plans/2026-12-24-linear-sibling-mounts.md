# Render sibling uni-dom components in linear time

## Goals

- Rendering n components into one parent takes time linear in n, so a long unwindowed list of components costs about as much as one of plain elements.

## Background

- `onMount` must run after the render, once the element is in place. The renderer gets that delay by giving each component its own `MutationObserver` on the shared parent and inserting the element a second time.
- Every observer on the parent gets a record for every later insertion, so n siblings queue about n² records.
- The check meant to skip components without an `onMount` never matches, so every component pays.
- PR 1538 made `onMount` run once per mount, inner before outer, paired with one `beforeUnmount`. Those guarantees stay.

## Design

Lane: Express. An internal performance fix, pre-approved for this goal run.

- All components rendered in one task share one report: a list of pending mounts, run in render order, so an inner component is still first.
- The report still comes from a `MutationObserver`, now one per batch on a private node. It keeps `onMount` at the same point relative to promises and the app's own observers, which a plain microtask would shift.
- The element is no longer inserted a second time.
- An `onMount` that throws still doesn't stop the others.
- Tests count observers and records, not time.

## Alternatives and Why Not?

- **`queueMicrotask`.** Simpler, but `onMount` could then run after a promise callback it runs before today.
- **One observer per parent.** Needs a map of parents and still gets a record per insertion.
- **Skip components without `onMount`.** Leaves components with one quadratic.
