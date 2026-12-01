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

- **A nested failure ends `flatMap` and `transformRx`.** Nothing follows it, and the function is not called again. An input failure also ends `flatMap` and cancels its nested stream. `transformRx` still passes an input failure to its function, so it can recover as today. The live Lean model gets the same rules, with a proof that nothing follows the end, and its cases are regenerated.
- **The input is dropped at once and cancelled at its next value or error**, not at the failure. The completion of `Rx.future`, `Rx.single`, and other one-value inputs still arrives, so their `concat` cleanup runs. **To confirm.** Costs:
  - A silent input stays subscribed until it speaks or the caller cancels.
  - A live input that sends another value after the failure, and only then completes, no longer reaches its `concat`. `Rx.fromSeq` and `RxSource` inputs already stop at a `Stop` answer today.
- **A one-shot source whose handler threw sends `OnError`, then `OnCompletion`**, also when the handler throws on the `OnError`. It has sent all its values, so it completed. A live stream such as `clicks.flatMap(x => Rx.single(x))` goes on.
  - `NestedStreamTracker` no longer treats a plain `OnError` as an end, and a nested stream whose subscription throws is dropped. `parFlatMap` still ends a slot at any error, as documented. `FanIn`'s value of another thread needs no completion of its own, since its source still ends its slot.
  - `zip` and `join` stop forwarding the plain/resumable distinction. `materialize` keeps its contract (it ends at the first error) and drops what follows.
  - `RxSource` reads its next event when `next` ends, not at its `OnError`.
  - Breaking: `concat` goes on to its next stream after a handler threw. Code that reports an error and then a success would now report both, so the access log and the SSE handler (`onError`, then `onCompletion`) get a guard. The other `concat` users in `uni` are audited.
- **An end waits for a value that another thread is delivering**, in `flatMap`, `transformRx`, and `recoverWith`, as in `merge`. **To confirm**, as it costs promptness: if the value's handler blocks, the failure waits until it returns. Today the failure overtakes the value.
  - Only ends wait. Values are not queued or reordered, and downstream is never called under a lock. An end raised by the delivering thread itself goes out at once, so a handler cannot wait for itself.
  - A cancel drops a waiting end. A `Stop` does not, since `concat` cleanup needs the end. A handler that throws does not lose it: the end is still sent, and the exception is reported as unhandled.
- **`timeout` can reach a source that blocks while being subscribed.** It runs its input through a child runner that remembers the `RxSource`s subscribed before the first event, and cancels them when it fires. Nested timeouts chain, and the list is released at the first event, the timeout, or a cancel. Streams that the input's functions subscribe on their own are not affected.
- **`RxBlockingQueue` wakes the cancelled reader itself** instead of adding an `OnError` to the queue, which another reader could take, or a later one find. A source's cancel runs once. An element put while the queue's reader is cancelled stays in the queue.
- **Kept, with the reason:**
  - A thread blocked in user code (`Rx.single(Thread.sleep(...))`) is not interrupted, as the interrupt could hit unrelated work on that thread.
  - A blocking input of `flatMap` with no `timeout` stays blocked until its next element. Only an operator that can fire during the subscription needs to reach it.
  - An element taken just before the timeout fires is dropped with it, as for any source.
- **`ResumableError` stays** although nothing depends on it any more, because `RxState.scala` raises it. It can be removed after #1268.
- Tests cover each case on JVM, JS, and Native, with thread tests on JVM and Native: two readers of one queue, an element racing with the timeout, and a cancel, `Stop`, or exception while an end waits. A benchmark runs 8 threads on unrelated streams before and after. Both amended ADRs and `docs/rx/events.md` are updated.

## Alternatives and Why Not?

- **Cancel the input at the failure**, as `recoverWith` and `merge` do. Releases an idle connection at once, but skips the `concat` cleanup of an input that has not completed yet.
- **Cancel at the failure unless the input is delivering.** Keeps most cleanup, but leaves a race between the value and the completion of `Rx.future` in which cleanup is lost.
- **`OnFailure` when a handler throws.** Ends a live stream because one handler call threw.
- **`recoverWith` ignores errors of its own downstream.** It cannot tell them from its input's errors.
- **Never cancel the input, only drop its events.** Cleanup always runs when the input completes, but a live input stays subscribed until the caller cancels.
- **Keep the late event after a failure (limit 4).** A runner drops it, and no failure ever waits. But operators in between still see an event after the end.
- **Full owner-thread delivery, as in `FanIn`.** Also serializes and queues values. Only the end needs ordering here.
- **A thread-local for the timeout's sources.** Would also catch unrelated streams subscribed on the same thread.
