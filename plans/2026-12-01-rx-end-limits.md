# Fix the four limits left by the terminal-error change

## Goals

- Nothing follows the failure of `flatMap`, `transformRx`, or `recoverWith`, whichever thread an event comes from.
- A `recoverWith` whose handler threw on a value completes instead of waiting forever.
- A timeout frees a thread that is blocked reading an `RxBlockingQueue`.
- The limits list in `2026-11-21-rx-resumable-error.md` keeps only what cannot be fixed, with the reason.

## Background

- #1267 left four limits. Its notes marked three of them as only read, or not reproduced. All four now reproduce with failing tests (JVM):
  - `flatMap` and `transformRx` go on after a nested failure or timeout. A live input calls the function again, and a second failure follows.
  - `single`, `const`, async sources, `lastOption`, `timer`, and `nextFrame` report a throwing handler as `OnError` and never end. `recoverWith` hangs, and so do `recover` and `merge`.
  - After a timeout, a thread blocked in `RxBlockingQueue` stays blocked, and the next element put in the queue is lost.
  - A value that another thread is delivering arrives after the `OnFailure`. `flatMap` and `recoverWith` have this too, not only `transformRx`.
- The R3 model (`RxR3Ops.lean`) already says a nested failure ends `flatMap`. Only the live model (`RxLive.lean`) lets it go on, because it copied `RxRunner`.
- Cancelling the input right at a nested failure can lose cleanup. `startAndAwait(block).flatMap(...)` stops the server in a `concat` on its input. A `Rx.future` sends its value, then its completion: a cancel in between means the server never stops.
- #1268 is open and owns `RxVar.scala` and `RxState.scala`. This work does not touch them.

## Design

Lane: Standard. These are breaking event changes, and the direction has not been approved.

- **A failure ends `flatMap` and `transformRx`.** An `OnFailure` of the nested stream or of the input is the last event. The function is not called again, and the nested stream is cancelled. The live Lean model gets the same rule, with a proof that nothing follows a failure, and its cases are regenerated.
- **The input is dropped at once and cancelled at its next value or error**, not at the failure. Its completion still arrives, so a `concat` cleanup in the input runs. Cost: an input that stays silent keeps its subscription until it speaks or the caller cancels. This is the main choice to confirm.
- **A one-shot source whose handler threw sends `OnError`, then `OnCompletion`.** It has sent all its values, so it completed. `OnError` then never ends a stream anywhere, and a live stream such as `clicks.flatMap(x => Rx.single(x))` goes on.
  - `NestedStreamTracker`, `zip`, and `join` stop treating a plain `OnError` as an end.
  - `materialize` reports an `OnError` as a value and no longer completes there. Otherwise it would complete twice.
  - Visible: after a handler throws, `concat` goes on to its next stream, so cleanup runs. `RxSource` reads its next event when `next` ends, not at its `OnError`.
  - A nested stream whose subscription throws is dropped, so its operator can still complete.
- **A failure waits for a delivery in progress.** Each of the three operators counts its deliveries in one atomic field. An end closes it; the last delivery to leave sends the end. No lock is held, and nothing is queued but the end, so values are not reordered or serialized. Visible: an end raised inside a value's handler arrives after that handler returns.
- **`timeout` can reach a source that blocks while being subscribed.** It runs its input through a child runner that remembers the `RxSource`s subscribed before the first event, and cancels them when it fires. Streams that the input's functions subscribe on their own use the normal runner, so they are not affected.
- **Kept, with the reason:** a thread blocked in user code (`Rx.single(Thread.sleep(...))`) is not interrupted, because an interrupt could hit unrelated work on that thread. A blocking input of `flatMap` outside `timeout` stays blocked until its next element, for the same reason it does after any downstream stop.
- **`ResumableError` stays** although nothing depends on it any more, because `RxState.scala` raises it. It can be removed after #1268.
- Tests cover each case on JVM, JS, and Native, with thread tests on JVM and Native. A benchmark runs 8 threads on unrelated streams before and after.

## Alternatives and Why Not?

- **Cancel the input at the failure**, as `recoverWith` and `merge` do. Releases an idle connection at once, but skips the `concat` cleanup of an input that has not completed yet.
- **Cancel at the failure unless the input is delivering.** Keeps most cleanup, but leaves a race between the value and the completion of `Rx.future` in which cleanup is lost.
- **`OnFailure` when a handler throws.** Ends a live stream because one handler call threw.
- **`recoverWith` ignores errors of its own downstream.** It cannot tell them from its input's errors.
- **Owner-thread delivery, as in `FanIn`.** Also serializes values, but costs a lock and a queue on every event. Only the end needs ordering here.
- **A thread-local for the timeout's sources.** Would also catch unrelated streams subscribed on the same thread.
