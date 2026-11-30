# Rx.changes

## Goals

- Let a derived `Rx` emit only when its value changes, so a DOM section is not rendered again and a
  `flatMap` does not restart for an equal value.

## Background

- `RxVar` skips an equal value, but `map` and `join` over it emit on every source change.
- `Dock` has a private `distinct` helper (`scan`, `filter`, and `map`) with 13 uses.
- R3 has the same operator as `DistinctUntilChanged`; fs2 and ZIO streams call it `changes`.

## Design

- Lane: Standard (new public API). The direction was agreed in the R3 operator review.
- `rx.changes` compares with `==`; `rx.changesBy(key)` compares a key.
- The previous key belongs to the subscription, as the accumulator of `scan` does.
- A failing key function raises a resumable error and keeps the previous key.
- The Lean model proves that the output never repeats a value, ends with its input, and leaves an
  input without repeats unchanged. `RxSpecTest` replays the generated cases.

## Alternatives and Why Not?

- `distinctUntilChanged`: precise, but long for an operator used this often.
- `distinct`, dropping every value seen before: it keeps all past values in memory.
- A custom equality function: a key covers the uses found so far.
- Deduplicating in `map`: it would hide events from code that counts them.
