# Rx

This page owns the shape of Rx's public API and its delivery model. User-facing behavior is in [`docs/rx/`](../docs/rx/), and the event rules are checked by the Lean models in [`spec/lean/`](../spec/lean/README.md).

## API shape

- An Rx update is one value. State that changes together is one `RxVar` of a case class, never a block-shaped API like the removed `Rx.batch`. Never `join` two values derived from one variable: it emits mixed pairs.
- `Rx.computed` lists its inputs: automatic dependency tracking would miss reads made in later callbacks.
- Rx is cold: a `map` runs once per subscription, so each binding of `rows.map(f)` gets its own result, and state tied to that result's identity never matches across bindings. When every input is state, use `Rx.computed`, which runs once per change; otherwise derive once and publish through an `RxVar`.
- No new operators for overlapping inner streams: `flatMap` keeps the latest, and `parFlatMap(1)` keeps order.

## Delivery

- `RxVar` can be ephemeral: it does not guarantee that subscribers see every change, and concurrent `update(_ + 1)` can lose an increment. Don't add locking or a delivery queue to it without a real bug; locking updates added deadlocks.
- Each `RxVar`, and each `merge`, `parFlatMap`, `join`, and `zip` (through `OwnerDelivery`), delivers on one owner thread at a time, outside its lock. Deliveries of one variable never overlap, which `v.join(v.map(f))` relies on. A source that notifies while holding its own monitor can still deadlock: a subclass that writes under its own lock, as `SettingStore` does, stores the value there with `RxVar.store` and runs the returned delivery after releasing the lock.
- After a nested failure, `flatMap` and `transformRx` cancel their input at its next event, not at once, so a source that sends a value and then completes (`Rx.future`) is not cut between the two; an end waits for another thread's delivery in progress.
- `RxScheduler.blocking` (and so `Fiber`) uses virtual threads only on JDK 24 and later. On JDK 21 to 23, a virtual thread that blocks inside `synchronized` pins its carrier thread. Fibers never run on `RxScheduler.default`, so a blocked fiber can't starve CPU work.
- Hundreds of chained synchronous stages (`concat`, `foldLeft` of `flatMap`s, `parSequenceN` over thousands of already-completed items) overflow the stack, and on a pool thread the error can be swallowed, so a CI job hangs. Keep chains short, materialize into `Rx.fromSeq`, or hop threads with `Rx.delay(0, ...)` between batches.

- A source that emits inside its own subscribe call (`fromSeq`, `fromIterator`) returns its `Cancelable` only at its end. Code that must stop such a source, as the HTTP servers do at a disconnect, uses `RxRunner.runCancelable`. A new source that loops this way must register with `early`, and remove itself when it ends.
- Backpressure on the JVM and Native is a blocked `effect`: the source reads on once it returns. Netty blocks only where `RxRunner.isOnDemand` holds: the stream's own thread, `fromIterator`, and `RxBoundedQueue.offer`. The timer thread and `RxVar` setters serve other subscribers, and an event loop serves other connections, so blocking them would stall the process.

## Testing concurrency

- Test `merge`, `join`, and other operators that combine threads with raw sources (an `RxVar` subclass overriding `foreachEvent`), not `RxQueue`: `RxQueue` stops at `Stop`, hides exceptions, and serializes its own events, which hides ordering bugs.
