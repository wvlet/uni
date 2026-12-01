# Serialize join and zip without calling the downstream under a lock

## Goals

- Events of one `join` or `zip` never overlap. A `join` ends on the last values, a `zip` pairs every value in order, and nothing follows an end, whichever threads the inputs use (JVM and Native).
- No deadlock is added: the change must not bring back what #1263 and #1268 removed.

## Background

- Reproduced on `9d5122d5` (JVM). `CombinedStream` has no lock, so two inputs run its state changes and the downstream at the same time.
  - `join`, deterministic: while `(1,0)` is being delivered, another thread delivers `(1,1)`. The subscriber finishes `(1,0)` last and stays on it.
  - `v.join(v.map(f))` subscribed while another thread writes `v`, deterministic: `(1,0)` overlaps the `(0,0)` still being delivered.
  - An end, deterministic: a failure of `zip` or `join`, or the completion of `zip`, is delivered before the pair that another thread is still delivering.
  - `zip`, lost value: the gap is between its empty check and its dequeue, and no user code runs there. A temporary hook in that gap makes it deterministic: 2 is lost, 3 pairs with 20, and the stream gets a `NoSuchElementException`. Without the hook, 216 of 300 stress rounds produce a wrong sequence.
  - Two pairs of one `zip` overlap when one input emits on two threads, as `flatMap` can. Read in the code, and to be shown by a test.
- For a single thread, today's behavior has details to keep: the completion check runs after the downstream answered a value, and is skipped if it answered `Stop`; a re-entrant event is delivered inside the outer one; a `Stop` closes nothing; a cancel only cancels the inputs; an `OnError` of an input is reported again at each event of another input until the first sends something else.
- A source's `Stop` answer is the only thing that stops an endless synchronous input.

## Design

Lane: Standard. Concurrent behavior changes, and the direction has not been approved.

- **One owner delivers.** The first thread to arrive owns the operator. Other threads leave their input event in a queue and return; the owner drains it before its own call returns. Waiting values are never merged, so `join` still sends every combination.
- **The queue holds input events, not combinations.** The owner takes the next event, updates the values and buffers, and chooses the output in one locked step, then delivers it outside the lock before it takes the next one. Only the owner chooses, so the choice order is the delivery order.
  - This differs from the launch prompt's "choose the combination and queue it in one locked step". Choosing on arrival would decide a completion, and whether an error hides a pair, before the downstream answered the events still queued. The rule's purpose holds: a combination is never chosen outside the lock, and never delivered after a newer one.
  - A failure closes the operator when it is accepted, so inputs stop queueing behind it. It is delivered after the events queued before it.
  - The check that runs after all inputs are subscribed goes through the same queue, as an event of no input.
- **All state is under the one lock**, including the inputs' subscriptions, so no field depends on Native's plain-field visibility.
- **A single thread sees no change**: with no other thread, the queue is empty and every event takes today's path. A re-entrant event is delivered before it returns, after any events queued before it.
- **Answers.** A queued event answers `Continue`. If the downstream then answers `Stop` to it, the next event of the same input is delivered too, but answers `Stop`, once. It is kept per input, since a `Stop` to one input's value must not stop the others.
- **An end** that is delivered drops whatever is queued, and later events answer `Stop`, as today.
- **A cancel** that drops an event of another thread closes the operator, since a gap would pair later `zip` values wrongly. Such a drop includes completions, so a `concat` after the operator may not run, as with `merge`. A cancel that meets no other thread behaves as today.
- **Exceptions.** An exception on the owner's own event reaches its source, after the ownership is released. One on another thread's event doesn't reach the owner's source: for a value the downstream gets an `OnError`, as with `FanIn`, unless an end was sent meanwhile or the operator was cancelled. Others go to `reportUnhandled`, and so does the owner's own exception if an end was delivered during the drain, as its source can no longer report it. That `OnError` is not recorded as the input's last event, so the next values still pair.
- **Sharing.** The ownership and queue part of `FanIn` (claim, drain, release, re-entrant drain, exception containment) moves to a small private base class that both use. `FanIn`'s behavior stays. `EndGate` orders only ends and lets values overlap. `HeldValueEmitter` queues re-entrant events, and closes on a `Stop`. Neither fits.

**Why this cannot deadlock**

- The lock is private, and it is a leaf: under it the code only touches its own arrays and queues. It never calls the downstream, a source, a cancel, a subscription, a logger, user `equals`, or `Throwable.addSuppressed`. A thread that holds it waits for nothing, so it can't be part of a cycle.
- Nothing waits for a delivery. A thread that is not the owner enqueues and returns, and a cancel doesn't wait either. So ownership is never waited on, and can't be part of a cycle.
- The owner always releases: the empty check and the release are one locked step, and a throw of any kind drains first and is rethrown after the release.
- The argument covers Rx's own locks only. The owner may run another thread's event while it holds a lock of its own, so **a source that emits while holding a monitor can still deadlock**. `SettingStore` does. A new narrow case: the downstream of a `join` of two stores writes the second store only for the second store's events. Today that write happens under its own store's monitor, and now may happen under the first one's. `merge` and `RxVar` already have this property, every single-owner design has it, and the fix belongs to the `SettingStore` item.
- With the owner's thread inside another operator (`RxVar`, `FanIn`, another `join`), each operator follows the same two rules, so nesting them adds no wait.
- Subscriptions of the inputs run outside ownership and the lock, as today: an input that emits while being subscribed takes ownership for that event only.

**Costs and limits (recorded in the completion-semantics ADR)**

- An event may be delivered on another thread, after the call that sent it returned. The queue is unbounded if the downstream is slow, and an owner keeps delivering while others keep sending.
- New restriction: downstream code must not block waiting for another event of the same `join` or `zip`. Today the other thread would deliver it, overlapping. `merge` has the same restriction.
- A synchronous endless stream that the downstream starts inside a delivery holds back other threads' events, also a failure that would stop it today. `merge` has the same limit.
- Two uncontended lock steps per event: claim and choose, then the completion check and release. Measured before and after with 1 and 8 threads.
- Not touched: `SettingStore`, the repeated `OnError` reports, and inputs that stay subscribed after an end.

Tests: thread tests for every race above, the end, cancel, answer, and exception rules, and deadlock cycles across `join`, `zip`, `RxVar`, `merge`, and `flatMap`; a stress run; planted bugs to show that they catch a downstream call under the lock and a choice outside it.

## Alternatives and Why Not?

- **Choose on arrival and queue the combinations:** decides completion and errors before the downstream answered earlier events, so the contended rules would differ from the single-thread ones.
- **Only lock the state, and deliver without an owner:** deliveries still overlap, and the older combination can finish last.
- **Reuse `FanIn` as it is:** it closes on a `Stop`, and `join` keeps receiving.
- **Keep only the latest value of each input while waiting:** bounds the queue of `join`, but drops combinations that queue inputs would have sent, and can't apply to `zip`.
- **Answer a queued event with the downstream's last answer to any input:** stops an innocent input.
- **A separate copy of the owner queue:** leaves `FanIn` untouched, but is about 80 duplicated lines of delicate code.
