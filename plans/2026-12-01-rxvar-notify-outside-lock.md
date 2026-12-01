# Call RxVar and Rx.future subscribers outside their locks

## Goals

- Threads whose subscribers subscribe to, write, stop, or cancel each other's `RxVar` or `Rx.future` cannot deadlock on those locks, on JVM and Native. `SettingStore`, which writes under its own monitor, is out of scope.

## Background

- The cycle is real. A two-variable test covers eight kinds of delivery (subscription, write, write of a computed's input, `stop`, `setException`, a future's value, its failure, and replay) and four reactions. All 32 cases deadlock on `04eb4c67` (JVM).
- The lock also gives guarantees to keep: deliveries of one variable don't overlap, a subscriber gets the current state and later updates once each, and a future's end is replayed exactly once.
- `join` and `zip` keep unsynchronized state, so `v.join(v.map(f))` relies on the first one when two threads write `v`.
- `RxVar` need not propagate every change, and a single-threaded re-entrant write leaves later subscribers on the older value. That order is a known limit, and stays. #1229 is not a precedent to reverse: it ran updaters under the lock.
- A computed's subscribers are already called without a lock.

## Design

Lane: Express — a bug fix with a reproduced cause and no API change. The launch prompt says not to merge, so the PR stays open.

- The lock guards state only. The first thread to deliver owns the variable's deliveries, and runs them outside the lock. Other threads leave their event to it and return. A nested delivery of the same thread runs at once, as today.
- Waiting writes are merged: the owner sends the latest value, unless a subscriber already has an equal one and no forced write came since. Ends are not merged, except that a subscription that is starting keeps only the last one.
- A subscription sends the current state on its own thread before it returns, even when another thread owns the deliveries, as callers read the value right after subscribing. Events that arrive meanwhile are kept for it and sent afterwards, a missed value before an end.
- A write stores its value and takes its list of subscribers in one locked step, and a subscriber registers and reads the state in one, so neither an update nor an end reaches it twice.
- `FutureVar` stores the value and its end in one locked step, and delivers both outside it.
- The epoch of a computed's input advances in the same locked step as the value, so it has advanced before that write can be delivered.
- The lock is not the variable's own monitor, which subclasses such as `SettingStore` use.
- Behavior changes to record in the 2026-11-30 ADR (with short updates to the 2026-10-14, 2026-10-19, and 2026-10-27 ones):
  - A write that meets another thread's delivery returns before its value is delivered, and intermediate values may be skipped.
  - `cancel` no longer waits for a delivery in flight on another thread.
  - Code downstream of another thread's write may run on the owner's thread, and its misuse errors are thrown there.
  - The owner's call returns only once no delivery waits, so other threads that keep writing prolong it. Ends and catch-ups queue without a bound.
- Known limits: a subscription may overlap a delivery to the variable's other subscribers, so `v.join(v.map(f))` subscribed while another thread writes `v` races, as a join of two variables already does. Two `SettingStore`s whose subscribers write each other can still deadlock (follow-up).
- Tests: the 32 cases, exact-once delivery while subscribing, cancelling, and completing, no overlap, and last value after concurrent writes; on JVM and Native. Write costs before and after, with 1 and 8 threads, go in the PR.

## Alternatives and Why Not?

- **Deliver without any ownership:** two writers could reach a subscriber at once, or leave it on the older value.
- **Ownership per subscriber:** two writers could be in both inputs of `v.join(v.map(f))`. Also one atomic step per subscriber and write.
- **Queue a new subscriber's first value too:** `foreach` would return before it.
- **Lock order or `tryLock`:** downstream code is arbitrary, so there is no order, and `tryLock` would drop events.
