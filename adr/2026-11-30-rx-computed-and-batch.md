# Glitch-free derived state: `Rx.computed` and `Rx.batch`

Design note: `plans/2026-11-30-rx-computed-and-batch.md`.

## Context

`RxVar` delivers a write at once, depth first, and operators are cold. `a.join(a.map(f))` therefore emits a mix of old and new values, related writes reach the UI one by one, and a `map` runs once per subscriber.

## Decision

- **State is separate from streams.** `RxState` has a current value: `RxVar`, `RxOptionVar`, and `RxComputed`. Operators keep their semantics.
- **Inputs are explicit.** Reading unlisted state or writing state inside the function throws `RxStateException` to the caller of `get` or to the writer, after the other subscribers were served. Errors are collected per thread during a delivery and thrown once, by the outermost write, batch, or subscription, so no subscriber or end is skipped. Misuse doesn't become an `OnError`, which a DOM section would only log, except when an operator's own function (`map`) calls `get`: operators turn any exception of their function into one.
- **A cell's identity is the version.** Each write stores a new cell, and a computed is current while its inputs still have the cells it was computed from. A counter could repeat when two threads write at once. A global epoch limits the check to once per node and write.
- **Subscribers register on the root variables.** A computed has no subscription to its inputs, so there is no activation, reference count, or dispose. The roots are fixed when it is created.
- **One delivery order.** A batch, and an unbatched write that reaches a subscribed computed, call the subscribers of all affected state in the order they subscribed. Each receives the current value if it differs from what it last received. Other unbatched writes are delivered as before.
- **No computed lock.** A result is stored only if its inputs didn't change meanwhile. A delivery counter per subscriber keeps its calls from overlapping: a thread that finds one running leaves the newest value to it. A variable's own subscribers are still called under its lock, one variable at a time.
- **No rollback** in `batch`, and a body that returns an `Rx` or `Future` doesn't compile (`RxBatchBody`).
- A subscriber completes when all roots completed while it was subscribed, as with `join`, since an `RxVar` doesn't replay its end.

## Alternatives

- Automatic dependency tracking: dependencies vary with the branch taken, and a read in a later callback is silently untracked.
- A glitch-free `join`: it also combines event streams, where every emission counts.
- Edges between computed values with reference counts: subscribing and writing take locks in opposite orders.
- A queue for all `RxVar` writes: changes when `:=` takes effect everywhere.

## Consequences

- A variable with a subscribed computed delivers current values, so a re-entrant write no longer ends with an older value for its own subscribers.
- `forceUpdate` re-runs a computed, but an equal result isn't emitted. State mutated in place needs `map`.
- The order rule needs sources that subscribe to all inputs before they emit. `merge` doesn't.
- Consistency covers writes on one thread. With several writers, the last value is right.
- Code that mirrors a variable by subscribing, such as `GatedVar.follow`, catches up when the batch ends.
