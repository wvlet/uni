# Internal `ResumableError`, toward `OnError` that never ends a stream

## Context

Step 2 of `plans/2026-11-21-rx-r3-event-model.md`. The Lean models `spec/lean/UniSpec/RxR3.lean`
and `RxR3Ops.lean` show that R3's split of an error into a non-terminal one and a terminal failure
covers both run modes. Today's default mode is that model with each non-terminal error turned into
a failure before the sink (`default_mode_eq`, `flatMap_default_eq`, `take_default_eq`).
Continuous mode over a live source is the model as is (`continuous_mode_eq`). Before an operator
can act on the difference, the event has to carry it.

## Decision

The target public events (step 3):

- `OnError(e)` never ends a stream: it is always resumable.
- A stream ends only with `OnCompletion(result)`, which carries a `Result` (R3's
  `OnCompleted(Result)`). A source that fails (`RxVar.setException`, a failed `Rx.future`,
  `Rx.exception`) ends with a failed completion.

Events name what happened, as `OnNext` does. An R3-style `OnErrorResume` names what to do next,
so it is not used as a public name.

To get there one operator at a time, step 2 adds an internal marker and changes nothing visible:

- `private[rx] final class ResumableError` extends the `OnError` case class. `case OnError(e)`
  matches it, and `ResumableError(e) == OnError(e)`, so every operator keeps treating it as
  today's `OnError`. In step 3 an operator opts in by matching `case ResumableError(e)` first.
- Operators raise it when their own function throws on a value: `map`, `filter`, `scan`, the
  `flatMap` and `transformRx` functions, `split`'s key, `tap`/`tapOn`, and `transform`/
  `transformTry` on a value. An error raised while handling an error keeps that error's kind
  (`ResumableError.like`). Sources keep a plain `OnError`, and so do the `recover`/`recoverWith`
  functions and `parFlatMap`, which step 3 revisits.
- `RxRunner.run`, `runOnce`, and `runContinuously` give their effect a plain `OnError`
  (`ResumableError.toPublic`), so user code, uni-dom, HTTP/RPC, and uni-test never see the
  marker. Public events change once, at the step 3 consolidation, not twice.
- An operator that rebuilds an error from its throwable (`OnError(e)`) instead of forwarding the
  event may drop the mark. That is invisible now and is fixed per operator in step 3.

## Consequences

- No behavior change: the Lean-generated spec suites and all existing tests pass unchanged.
- Step 3 is a breaking change. Amended 2026-11-21: an earlier version said a class-carrying
  `OnCompletion` makes each `case OnCompletion =>` site fail to compile. It does not: the old
  pattern compiles with an "Unreachable case" warning and never matches. See
  `2026-11-21-rx-oncompletion-result.md` for the shape chosen and how the sites were found.
  Code that treats `OnError` as terminal keeps today's default-mode behavior, because the model
  proves default mode is that conversion.
- `recoverWith` is the one known behavior change (`RxR3Ops.lean`, `old_default_inconsistent`).
  RPC server streaming needs a terminal conversion before its `recoverWith`.
- Amended 2026-12-01: `NestedStreamTracker` now acts on the mark: a `ResumableError` does not end a
  nested stream, and a plain `OnError` does. An operator must therefore raise a `ResumableError`
  whenever its stream goes on. `parFlatMap` does so when its function throws, and `recover`,
  `recoverWith`, and `transformRx` do so when their function throws on a `ResumableError`. `zip` and
  `join` do so unless a source reported a plain `OnError`.
- Amended 2026-12-01: `timeout` and a `transformRx` function that throws on an `OnFailure` end with
  `OnFailure`, and nothing follows it. Before, their last event was a plain `OnError`, so
  `timeout(...).recoverWith` never completed. A failed `RxBoundedQueue` also ends with `OnFailure`;
  it reported an `OnError` at every read, forever, and a handler that threw stalled
  its reader. Breaking: a timed-out stream now ends
  `runContinuously`, `merge`, and `parFlatMap`, so recover inside the nested stream to go on.
  A throwing `transformTry` function raises a `ResumableError` on a value and ends with `OnFailure`
  on a failure, as `transform` does, and a throwing `Rx.fromSeq` argument ends with `OnFailure`.
  uni-dom treats an `OnFailure` of a rendered stream as an `OnError`: it logs a warning, and clears
  the section. Before, it ignored a failed end.
- Amended 2026-12-01 (`plans/2026-12-01-rx-end-limits.md`): an `OnError` never ends a stream. A
  one-value source (`TryOp`, `SingleOp`, `TimerOp`, `AsyncOp`, `NextFrameOp`, `LastOp`) whose
  downstream threw on its value sends `OnError`, then `OnCompletion`, because it has sent all it had.
  An `OnFailure` there would end a live stream when one call of a handler throws, as in
  `clicks.flatMap(x => Rx.single(x))`. Breaking: `concat` goes on after a handler threw. Code that
  reports an error and then a success must guard against both, as the access log and the SSE handler
  now do. `recover` of an `OnFailure` sends `OnFailure` when its downstream throws, because its input
  has ended. Nothing depends on the `ResumableError` mark any more, so it can be removed.
- Amended 2026-12-01: a nested `OnFailure` ends `flatMap` and `transformRx`, and an input `OnFailure`
  ends `flatMap` (`switch_over` in `RxLive.lean`). The input's events are dropped from then on, and
  it is cancelled at its next value or error. Not at the failure: `Rx.future` sends its value, then
  its completion, and a cancel in between loses the `concat` cleanup in the input, such as the
  server stop of `startAndAwait`. `recoverWith` still cancels its input at once.
- Amended 2026-12-01: an end of `flatMap`, `transformRx`, or `recoverWith` waits for the values and
  errors that other threads are delivering (`EndGate`), so nothing follows it. A cancel drops a
  waiting end; a downstream `Stop` does not, as `concat` needs it. An end raised by the delivering
  thread goes out at once. An exception of a handler that comes after the end was accepted is
  reported as unhandled, since no event can carry it.
- Amended 2026-12-01: `timeout` cancels an `RxSource` that blocks while being subscribed, through a
  child runner that knows the sources subscribed before the first event. `Rx.fromSeq` stops its
  loop the same way. `RxBlockingQueue` wakes the
  cancelled reader without adding an event to the queue, which another reader could take.
- `RxSource.cancelNext` of other sources adds an `OnError` only to wake a blocked reader, after the
  subscription was cancelled, and once per subscription. Remaining limits:
  - If a handler blocks, a failure from another thread waits until it returns, as in `merge`. Sending
    it earlier would let the value's later events follow the end.
  - After a nested failure, a silent input stays subscribed until its next event or the caller's
    cancel. A live input that sends a value before it completes does not reach a `concat` in it.
  - A thread blocked in user code, such as `Rx.single(Thread.sleep(...))`, is not interrupted by
    `timeout`: the interrupt could hit unrelated work on that thread.
  - A blocking input of `flatMap` without `timeout` stays blocked until its next element.
  - An element that a reader took just before the timeout fired is dropped with it.
- Amended 2026-12-01 (`plans/2026-12-01-rx-resumable-error-removal.md`): `ResumableError` is
  removed, as no `OnError` ends a stream and nothing read the mark. Operators raise a plain
  `OnError`. `run` and `runOnce` still turn an `OnError` into `OnFailure`. The parts of this ADR
  about the mark are history.
