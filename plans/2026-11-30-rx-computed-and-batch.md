# Glitch-free derived state: `Rx.computed` and `Rx.batch`

## Goals

- State derived from several `RxVar`s never shows a mix of old and new values.
- A derived value is computed once per change, however many places bind it.
- Several related writes reach the UI as one change.
- Mistakes fail at compile time or with a clear error, so a person or an AI agent doesn't ship a UI that only looks right.

## Background

- `RxVar` delivers a write at once, depth first, and operators are cold. A probe on the JVM showed:
  - `a.join(a.map(_ * 10))`, after `a := 2`: `(1,10)`, `(2,10)`, `(2,20)`. The middle pair never existed.
  - `p := "p2"; q := "q2"` with `p.join(q)`: `(p1,q1)`, `(p2,q1)`, `(p2,q2)`.
  - A `map` with two subscribers runs twice per change. `.cache` doesn't help: it replays the last value, but each subscriber still runs its own upstream.
- The probe also found a bug. With `c.flatMap(x => c.map(y => s"${x}/${y}"))`, `c := false` emits `false/false` and then `true/false`, and stays there. `RxVar` iterates over a snapshot of its subscribers, so one cancelled during the delivery is still called. `DomRenderer` already works around this with its own `cancelled` flags.
- `RxVar` is ephemeral state and doesn't promise to deliver every change. PR 1229 was closed because taking its lock around updates added deadlocks. This design adds no lock around user code and doesn't queue events.
- Code relies on an unbatched write being delivered before `:=` returns, such as reading the DOM or moving focus afterwards. That must not change.
- `SettingStore`, `StorageVar`, and `GatedVar` extend `RxVar` and override `update`.

## Design

Lane: Standard — a new public API in uni-core.

### User flow

- An app developer has state in `RxVar`s and binds a value derived from two or more of them.
- They write `val total = Rx.computed(price, quantity)(_ * _)` and bind `total` like any `Rx`. They can read it with `total.get`.
- An action that changes both writes them in one batch: `Rx.batch { price := 20; quantity := 3 }`.
- They know it worked because each binding receives one value, and a test can assert the exact values seen.
- Backing out is local: replace `computed` with `join` and `map`, or remove the `batch`. Code that uses neither is unaffected.

### `Rx.computed`

- The inputs are listed explicitly, as with `join`, and must be state with a current value: an `RxVar`, an `RxOptionVar`, or another computed.
- It stores its value and runs `f` once per change, shared by all subscribers. It emits only when the outcome differs. An error is a different outcome, so the next success is always emitted, even when it equals the value before the error.
- A write marks computed values as out of date. Each subscriber is then given the value worked out from the inputs' current values, so it can't receive a mixed or older one.
- It subscribes to its inputs only while it has a subscriber. Without one, `get` checks whether an input changed since the last run. So it needs no owner or dispose call.
- `f` must be pure. Writing state, reading state that isn't listed, or reading the computed itself (a cycle through a `lazy val`) is a misuse error. It is thrown to the caller of `get`, or to the writer after the other subscribers were served. It never becomes an `OnError`, which a DOM section would only log.
- Other exceptions from `f` are rethrown by `get` and reach subscribers as `OnError`, including a subscriber that attaches while the error lasts.
- It completes when all inputs have completed while it was subscribed, and forwards their errors. This state is shared by its subscribers and reset when the last one leaves, because an `RxVar` doesn't replay its end. `get` keeps working after an end.

### `Rx.batch`

- A write inside a batch changes the variable at once, so `get` (also of a computed) reads the new value. Only notifications wait for the end of the outermost batch.
- The last value delivered is tracked per subscriber. At the end, each one receives the current value only if it differs from what it last received, or a write was forced. This stays correct when it subscribed inside the batch or another thread wrote in between.
- If the body throws, the writes made so far are kept and notified, and the exception is rethrown. There is no rollback, so it isn't called a transaction.
- A body that returns an `Rx` or a `Future` doesn't compile: later asynchronous writes would be outside the batch.
- `stop()` and `setException` inside a batch wait too, after the variable's value.

### Delivery order

- One rule covers a batch and an unbatched write that reaches a computed: mark everything affected, then call the subscribers of the variables and the computed values in the order they subscribed, before `:=` or `batch` returns.
- So an outer DOM section updates first and cancels inner ones, whichever of them binds the variable or the computed. Without this, swapping `map` for `computed` could break nested sections.
- This holds for sections on variables, `computed`, `map`, and `join`, which subscribe to all inputs before they first emit (for `join`, before its first pair). It doesn't hold for `merge`, which can render from one source before it subscribes to the next.
- A subscriber that writes state is delivered to at once, depth first, as today. The outer delivery then reads current values and skips subscribers that already have them. A batch opened by a subscriber ends on its own.
- A write that reaches no computed, outside a batch, is delivered exactly as today.

### Threads

- The consistency guarantee covers writes made on one thread. A batch belongs to its thread, and another thread can read its variables between two writes.
- The last value is right even with several writers. A result of `f` is kept only if the inputs haven't changed since they were read, else it is computed again.
- No computed lock is held while running `f`, subscribing to inputs, or calling subscribers. Calls to one subscriber of a computed never overlap: a thread that finds a call in progress leaves the newest value to it.
- A batch takes each variable's existing lock only while calling one of its subscribers, one variable at a time.

### Limits

- Plain `join` over batched variables can still emit a mixed pair. Glitch-freedom comes from `computed`; `batch` makes one notification.
- Storage-backed variables save at the write. Code that mirrors a variable by subscribing to it, such as `GatedVar.follow`, catches up at the end of the batch.

### Delivery plan

- First, a separate small fix: `RxVar` skips a subscriber that was cancelled during the delivery. The order above depends on it.
- Then `computed` and `batch` together in shared uni-core code, with an ADR, docs, and the AI-agent pages and skill.
- uni-harness `ChatStore` is the first real use: its derived state becomes computed, and actions that write several variables (`newChat`, `select`) become batches, with a test of the values emitted.
- Tests compare random graphs and writes with a naive recomputation on JVM, JS, and Native. They also cover the review's traced cases: errors, re-entrant writes, nested DOM sections, misuse, and two writer threads.

## Alternatives and Why Not?

- **Track inputs automatically, `Rx.computed { price() * quantity() }`, as Vue and Solid do.** Shorter, and supports inputs that vary at run time. But dependencies then depend on which branch ran, a read in a later callback is silently untracked, and `get` versus a tracked read is easy to confuse. With explicit inputs, an unlisted read in `f` is an error.
- **Make `join` glitch-free.** It also combines event streams, where every emission counts. It would change existing behavior and leave the cold `map` problem.
- **Add a hot `share` or `hold` operator.** Solves repeated work, but not mixed values.
- **Use `sampleFrame`.** Hides most mixed values from the screen by delaying every update to the next frame, but `get` and handlers still see them.
- **Batch every event handler automatically, as React does.** Handlers that read the DOM or focus an element right after a write would break. Can be reconsidered after explicit batches have been used.
- **Queue all `RxVar` writes.** Changes when `:=` takes effect everywhere, against the earlier `RxVar` decision.

## Out of scope

- Inputs chosen at run time (`flatMap` still works, without the guarantee).
- Turning an arbitrary `Rx` into state. An `RxVar` written by a subscription does this today.
