# Deliver FanIn events outside its lock

## Goals

- A parallel Rx step (`merge`, `parFlatMap`, `parMapN`, `race`, `parSequenceN`) started from another one's value, completion, or error cannot deadlock on `FanIn`'s lock, on JVM and Native threads. `RxVar` and `Rx.future` notify subscribers under their own monitors; that is out of scope.

## Background

- `FanIn` joins concurrent streams, and serializes them by calling the downstream while holding its monitor. All three paths do so: values and `OnError` (`deliver`), `OnFailure` (`error`), and `OnCompletion` (`end`).
- The observed cycle: thread 1 holds A delivering its end, and the downstream subscribes B, which reads B's `stopped` under B's monitor. Thread 2 holds B delivering an error, and the downstream `recoverWith` cancels A.
- The monitor also gives guarantees that callers rely on: one event at a time, values before the end, at most one end, nothing after a Stop or a cancel, and visibility of unsynchronized downstream state.
- It also blocks a fast producer thread while the downstream is busy. Any such wait can be part of a cycle, so it cannot be kept.

## Design

Lane: Express — a bug fix with a supplied diagnosis, and no API change. The launch prompt says not to merge, so the PR stays open.

- The monitor guards only state. The first thread to arrive delivers outside it; events that arrive meanwhile from other threads go to a queue that the same thread drains.
- A re-entrant event is delivered before it returns, after the events queued before it, so a synchronous source still gets its real Stop.
- An accepted end closes the operator to later events, and is delivered after the events queued before it. A downstream Stop or a cancel drops the queue.
- A queued event answers Continue, since its real answer is not known yet. A downstream Stop is seen by the next event, and cancels the running streams.
- If the downstream throws on an event of another thread, that source can't see the exception, and the delivering one must not. A value's exception becomes an `OnError`, as single-value sources already do; the rest are logged.
- A parFlatMap slot that failed with a queued error ends after the error is delivered, so no queued value starts once the downstream answered Stop.
- `isStopped` reads a volatile field, so a subscribing loop never waits.
- Behavior changes to record in the ADR: `cancel` no longer waits for a delivery in flight on another thread, and a slow downstream queues events instead of blocking producers.
- Tests: deterministic two-operator cycles for the value, completion, error, and cancel paths; a randomized stress of nested and sequential operators with a timeout; serialization, ordering, Stop, cancel, throw, and stack-depth checks. The threaded tests run on JVM and Native, and deadlock without the fix; the shared ones run on JS too. Before/after timings of the common paths go in the PR.

## Alternatives and Why Not?

- **Lock ordering or `tryLock`:** downstream code is arbitrary, so no order exists.
- **Hand each delivery to a scheduler thread:** slower, and `uni-core` has no scheduler.
- **Bounded queue that blocks producers:** the wait brings back the cycle.
