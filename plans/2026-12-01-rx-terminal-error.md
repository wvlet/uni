# End a timed-out stream and a failed transformRx with OnFailure

## Goals

- `rx.timeout(...).recoverWith { case _ => fallback }` completes. Today it emits the fallback, then waits forever.
- A `transformRx` whose function throws on its input's failure ends, for the same reason.
- Nothing follows either end.

## Background

- `OnError` never ends a stream; only `OnCompletion` or `OnFailure` does. Both sites send a plain `OnError` as their last event. This is the known limit recorded in `2026-11-21-rx-resumable-error.md`.
- All reproduced on origin/main (JVM), including the two claims the item had only read in the code: `timeout` alone, and `timeout` before `recoverWith`, `recover`, `transform`, or `concat`.
- Found while reproducing:
  - A timeout that fires while the input is still being subscribed cannot cancel it: the input's values and completion follow the timeout.
  - A pending nested stream of `transformRx` keeps running after the function throws on the input's failure.
  - A throwing `transformTry` function and a throwing `Rx.fromSeq` argument also become a plain `OnError` at the source before them.
  - uni-dom matches only `OnError`, so a timeout would leave stale content with no warning once it is an `OnFailure`.
  - A failed `RxBoundedQueue` reports `OnError` on every read, so a `runContinuously` reader loops forever.

## Design

Lane: Standard, pre-approved. The work item gives the diagnosis and the direction; merging is held.

- `timeout` ends with `OnFailure(TimeoutException)`. The first event and the timeout race for one decision, and the loser sends nothing. An input that was still being subscribed is cancelled once its subscription returns.
- `transformRx` ends with `OnFailure` when its function throws on an input's `OnFailure`. The pending nested stream is dropped and cancelled first, and later input events are ignored.
- A failed `RxBoundedQueue` and a throwing `Rx.fromSeq` argument end with `OnFailure`. `transformTry` guards its function as `transform` does.
- uni-dom handles `OnFailure` as `OnError`: warn, and clear the section. This also shows other failed streams, such as a failed `Rx.future`.
- Breaking, with no deprecated alias: in `runContinuously`, a timeout now ends the stream; in `merge` and `parFlatMap` it ends the operator and cancels the others, as any failed source does. In `flatMap` it is the last event a runner reports, while a live input still calls the function (the Lean model's rule, unchanged). Recover inside the nested stream to go on.
- The sites that send a plain `OnError` because their downstream threw (`TryOp`, `SingleOp`, `TimerOp`, `AsyncOp`, `NextFrameOp`, `LastOp`, `FanIn`, `RxVar`/`RxComputed` subscribers) stay as they are. The source did not fail, and an `OnFailure` there would end a live stream because one handler call threw: `clicks.flatMap(x => Rx.single(x))`. So `NestedStreamTracker` keeps its rule for a plain `OnError`.
- Tests cover each case on every platform, with a runner that drops nothing after an end.

## Alternatives and Why Not?

- **Follow the `OnError` with `OnCompletion`.** A timed-out stream would count as completed, so `concat` would go on to its next stream.
- **Treat a plain `OnError` as an end in `recoverWith`.** Moves the problem into every operator, and a downstream that threw would end a live input.
