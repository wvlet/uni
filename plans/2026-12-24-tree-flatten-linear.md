# Flatten a uni-ui Tree with many siblings in linear time

## Goals

- A `Tree` with 100,000 siblings mounts, and opens or closes a row, in about 0.1 s instead of many seconds.

## Background

- `TreeModel.flatten` read `items.size` for every row. On a `List` that walks all the siblings, so n siblings cost n² steps, again on every open or close.
- Measured: at 100,000 `List` roots, `flatten` was nearly all of the mount time. The rest of the path is linear.

## Design

Lane: Express. A performance fix with a measured cause, pre-approved for this goal run.

- Count the siblings once per level.
- Return an `IndexedSeq`, since the list looks rows up by index on key presses.

## Alternatives and Why Not?

- **Convert the app's items to a `Vector` first.** It copies every level and fixes nothing more.
