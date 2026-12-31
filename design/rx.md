# Rx

This page owns the shape of Rx's public API and its delivery model. User-facing behavior is in [`docs/rx/`](../docs/rx/), and the event rules are checked by the Lean models in [`spec/lean/`](../spec/lean/README.md).

## API shape

- An Rx update is one value. State that changes together is one `RxVar` of a case class, never a block-shaped API like the removed `Rx.batch`. Never `join` two values derived from one variable: it emits mixed pairs.
- `Rx.computed` lists its inputs: automatic dependency tracking would miss reads made in later callbacks.
- Rx is cold: a `map` runs once per subscription, so each binding of `rows.map(f)` gets its own result, and state tied to that result's identity never matches across bindings. When every input is state, use `Rx.computed`, which runs once per change; otherwise derive once and publish through an `RxVar`.
- No new operators for overlapping inner streams: `flatMap` keeps the latest, and `parFlatMap(1)` keeps order.

## Delivery

- `RxVar` can be ephemeral: it does not guarantee that subscribers see every change, and concurrent `update(_ + 1)` can lose an increment. Its lock covers only storing the value and claiming the delivery, and its queue keeps only the latest of the waiting writes. Don't run the updater or subscribers under the lock, or queue every change, without a real bug; locking updates added deadlocks.
- Each `RxVar`, and each `merge`, `parFlatMap`, `join`, and `zip` (through `OwnerDelivery`), delivers on one owner thread at a time, outside its lock. Deliveries of one variable never overlap, which `v.join(v.map(f))` relies on. A source that notifies while holding its own monitor can still deadlock: a subclass that writes under its own lock, as `SettingStore` does, stores the value there with `RxVar.store` and runs the returned delivery after releasing the lock.
- After a nested failure, `flatMap` and `transformRx` cancel their input at its next event, not at once, so a source that sends a value and then completes (`Rx.future`) is not cut between the two; an end waits for another thread's delivery in progress.
- `RxScheduler.blocking` (and so `Fiber`) uses virtual threads on the JVM. This is why Uni requires JDK 24: on JDK 21 to 23, a virtual thread that blocks inside `synchronized` pins its carrier thread, and a few pinned threads stall the rest. Fibers never run on `RxScheduler.default`, so a blocked fiber can't starve CPU work.
- Hundreds of chained synchronous stages (`concat`, `foldLeft` of `flatMap`s, `parSequenceN` over thousands of already-completed items) overflow the stack, and on a pool thread the error can be swallowed, so a CI job hangs. Keep chains short, materialize into `Rx.fromSeq`, or hop threads with `Rx.delay(0, ...)` between batches.

- A source that emits inside its own subscribe call (`fromSeq`, `fromIterator`) returns its `Cancelable` only at its end. Code that must stop such a source, as the HTTP servers do at a disconnect, uses `RxRunner.runCancelable`. A new source that loops this way must register with `early`, and remove itself when it ends.
- Backpressure on the JVM and Native is a blocked `effect`: the source reads on once it returns. Netty blocks only where `RxRunner.isOnDemand` holds: the stream's own thread, `fromIterator`, and `RxBoundedQueue.offer`. The timer thread and `RxVar` setters serve other subscribers, and an event loop serves other connections, so blocking them would stall the process.
- Where no thread may block, a run is held back by its `RxValve`. The sink closes it, and a source that finds it closed leaves its continuation there and returns.
- An operator whose next input event replaces a nested stream (`flatMap`, `transformRx`, `recoverWith`) subscribes to its input through `HeldInput`. While the nested stream is paused at a valve further down, the input's events wait there and its sources pause, as they would behind a blocked thread. Otherwise the next value replaces a half-sent stream (`spec/lean/UniSpec/RxPause.lean`, a single-threaded model). Keep this rule in the operator: a rule on the sources misses values of merged sources, timers, and other threads.
- The held events include the end, so a failure of the input arrives after the paused stream. A sink that stops at a failure must cancel the run or open its valve, or paused resources stay open.
- A source that holds a connection or a file closes it in `RxSource.abandon`, too: a subscriber can stop without a cancel, and then nothing reads the rest.
- An operator that must undo something at the end of a stream (a permit, a resource) is built on `Rx.bracket`, not on `transform` or `transformRx`, which run once per event and not at a cancel, a downstream `Stop`, or the end of an empty stream. A bracket releases only after the nested brackets and iterators of its body have, also when they stay idle, block, or release asynchronously: a source that owns a resource holds the runner's `scope` until it has closed it.
- A stream that waits for a slot of its own `parFlatMap` waits for asynchronous work. It is not paused in this sense, and the next value may replace it.
- A new source that emits more than one value from one call checks `paused` before each. An operator that builds its own `RxRunner` passes the valve on.
- A continuation resumes on a pool thread on the JVM and Native, since the timer thread or an event loop may be what opens the valve.

## Testing concurrency

- Test `merge`, `join`, and other operators that combine threads with raw sources (an `RxVar` subclass overriding `foreachEvent`), not `RxQueue`: `RxQueue` stops at `Stop`, hides exceptions, and serializes its own events, which hides ordering bugs.
