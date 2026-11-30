# Rx end ordering and cancelled timers

## Goals

- `sampleFrame` and `throttleLast` never lose the last value to an end that arrives while it is being emitted.
- A cancelled Rx timer leaves its queue at once, so a fast source with a long `debounce` doesn't pile up timers.

## Background

- Both operators take the value under a lock or an atomic, but emit it outside. An end on another thread, or sent
  by the subscriber itself, is delivered first. `run` drops everything after the end, so the value is lost.
- `debounce` (#1231) already holds such an end. A third copy of that logic would drift.
- A `ScheduledThreadPoolExecutor` keeps a cancelled task until its due time unless remove-on-cancel is set. The JVM
  and Native pools don't set it.

## Design

Lane: Express — a bug fix with a clear diagnosis, no API change, and no always-gate area.

- The three operators share one emitter that keeps the latest value and delivers queued events one at a time.
  An end that arrives during an emission waits for it, then for the value still held.
- A downstream stop drops the queue and the held value, cancels the timer, and cancels the input, including when
  the input is still being subscribed.
- A throwing subscriber doesn't lose a queued end; the exception is rethrown after it.
- Each operator's documented behavior stays: `sampleFrame` flushes its value before an `OnError`, while `throttleLast`
  and `debounce` pass the error at once and keep the value.
- `sampleFrame` also holds an `OnError` that arrives during an emission, since `run` ends at it and would lose the value.
- `throttleLast` now stops its timer when the downstream stops at an `OnError`.
- A `sampleFrame` error is queued with the value held when it arrived, so a later value can't replace it.
- These pools set remove-on-cancel on the JVM and Native: `rx-timer`, both `RxScheduler` delay pools, and Native's
  combined scheduler pool. Scala Native 0.5.13 supports `setRemoveOnCancelPolicy`.
- Native's blocking delay pool was a `newSingleThreadScheduledExecutor`, whose wrapper hides the setting, so it
  becomes a pool of one thread.
- No Lean model or spec case covers these three operators, so none changes.
- Tests mirror `RxDebounceTest` and must fail without the fix. The timer tests read the queues of the real pools.

## Alternatives and Why Not?

- Holding the lock while emitting: a subscriber that waits on another thread could deadlock.
- Flushing `throttleLast` on `OnError`: changes its behavior, and the stream continues past the error.
- Purging the queue from time to time: more code than the executor's own setting.
