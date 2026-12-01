# Remove `Rx.batch`

## Goals

- The unit of change in Rx is a value, not a block of code. Remove the API that says otherwise before it is released.

## Background

- `Rx.batch` came with #1261 and is in no release. Only uni-harness uses it.
- It doesn't follow an Rx across an asynchronous step, and its compile-time guard can't tell.

## Design

Lane: Standard — removes a public API. Direction approved by the user.

- Remove `Rx.batch`, `RxBatchBody`, and the deferral of writes and ends. Keep `computed` and its delivery order.
- Teach one rule: what changes together goes in one variable, and what is derived uses `computed`.
- `ChatStore` holds one private `ChatState` and exposes computed values. Each action is one update.
- The tests that a chat change reaches the UI as one change stay.

## Alternatives and Why Not?

- **`rx.batched`, one batch per event.** The same boundary problem at the next asynchronous step.
- **Keep `batch` without the guard.** Still a code-shaped boundary beside value-shaped operators.
