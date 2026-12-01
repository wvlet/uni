# Keep `recoverWith` open until an async recovery of an `OnError` ends

## Goals

- An asynchronous recovery of an `OnError` delivers its value or failure. Today the stream completes
  first, with neither, and a runner that takes the first event (an RPC call, an async test) sees
  success with no value.

## Background

- Reproduced on `bcdd860d`: the work item's program gave `OnCompletion` in 30 of 30 runs.
- An `OnError` does not end the input, so its `OnCompletion` follows at once. `RecoverWithOp`
  forwards it while the recovery stream is pending, and drops the recovery stream's own completion.
- `flatMap` and `transformRx` already wait for both sides through `NestedStreamTracker`.
  `transformRx` is the only other operator that starts a nested stream from an `OnError`, and its
  simple case is correct.
- The tracker has a related fault, also reproduced. It counts any nested `OnError` as the nested
  stream's end. A nested stream that reports a throwing `map` and then waits for a future loses
  that value, in `transformRx` and in `flatMap`.
- The error kind tells the cases apart. A `ResumableError` (a throwing function) never ends its
  stream. A plain `OnError` can be the last event (`timeout`, a handler that threw), so it has to
  keep counting as an end, or those streams would never complete.
- The Lean models state the bug: `RecoverWith.onInput .done` in `RxLive.lean` and the `.done` case
  of `recoverWith` in `RxR3Ops.lean` complete with a recovery open.

## Design

Lane: Express: a fix with a clear diagnosis that touches no always-gate area. The launch prompt
says not to merge, so the PR is held.

- `recoverWith` uses `NestedStreamTracker`. It completes once the input and the current recovery
  stream have both ended, in either order.
- A recovered `OnError` leaves the input running, and the next input value still cancels and
  replaces the recovery stream.
- A recovered `OnFailure` keeps its rule: the input ended, so the stream continues as the recovery
  stream, with every event forwarded. The input is marked as ended before the recovery is
  subscribed. It does not use the tracker, which would end it at a plain `OnError`.
- An `OnFailure` of the current recovery stream, or of the input when unrecovered, ends the
  operator: nothing follows it, and the other side is cancelled. A late event of a replaced recovery
  stream cannot end it.
- In the tracker, a nested `ResumableError` no longer ends the nested stream. This corrects
  `flatMap` and `transformRx` too. A plain `OnError` ends it as before.
- An error that does not end its stream is now always raised as a `ResumableError`: a throwing
  `parFlatMap` function, and a throwing `recover`, `recoverWith`, or `transformRx` function on a
  `ResumableError`. A function that throws on an `OnFailure` is unchanged. A throwing `recoverWith`
  function drops the recovery it replaced, so the input's completion does not wait for it.
- `zip` and `join`, which rebuild the error, keep it resumable unless a source's error is plain.
- The tracker reports a nested stream's end only once, so the operator cannot complete twice.
- Behavior change in `flatMap`: `Rx.single(1).flatMap(_ => rxVar.map(throws))` stays open after the
  error while the var is live, as `flatMap_nested_resume` in `RxR3Ops.lean` says. It ships here
  because the recovery stream and `transformRx` share that rule. The ADRs are amended.
- Known limit, as before: an *input* whose last event is a plain `OnError` (`timeout`, or
  `transformRx` with a function that throws on an `OnFailure`) keeps `recoverWith` open, because
  no end follows. Such an operator should send `OnFailure`, which is a separate change.
- Both Lean models change, with a theorem that `recoverWith` completes only when both sides ended.
- Tests cover sync and async recoveries that succeed, fail, and are cancelled on all platforms.

## Alternatives and Why Not?

- **Use the tracker unchanged.** An `OnError` inside the recovery stream would still lose the
  async values after it.
- **No nested `OnError` ends a nested stream.** It is the target rule, but a timed-out nested
  stream reports only a plain `OnError`, so `flatMap` over it would never complete. Changing those
  sources to `OnFailure` is a separate breaking change.
- **End the input at a recovered `OnError`.** `adr/2026-11-21-rx-single-mode.md` decided that the
  input continues.
