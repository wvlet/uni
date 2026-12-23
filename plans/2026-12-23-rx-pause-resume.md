# Pause and resume Rx sources

## Goals

- A slow client of the Node.js server holds back the stream's source, so memory stays bounded. Today every unsent value is kept.
- `parFlatMap` stops reading its input while all its slots are busy, on every platform. With `parFlatMap(1)`, a client can do asynchronous work per value without piling up chunks.

## Background

- On the JVM and Native, backpressure is a blocked thread: the source reads on once the downstream returns. JavaScript can't block, so a source needs a signal.
- A blocked thread also keeps an order for free. When a nested stream of `flatMap` blocks, the outer source is stuck below it on the same call stack, so it can't emit the next value.
- That order matters: `flatMap` keeps only the latest nested stream. If a paused outer source resumed before its nested one, it would cancel a half-sent stream, and data would be lost.

## Design

Lane: Standard, pre-approved by the user for the auto-goal run. It changes the Rx core, but adds no public API.

- **A valve per run.** The sink closes the valve when it is full, and opens it later. A source that can wait checks the valve before it reads its next element, and leaves its continuation there if the valve is closed.
- **The valve is a first-in, first-out list.** Independent sources, such as two merged queues, take turns, and one that blocks doesn't hold the others back.
- **`flatMap`, `transformRx`, and `recoverWith` hold their input.** While the nested stream is paused by a valve further down, the events of the input wait in the operator, and the sources of the input pause. This is what happens behind a blocked thread, whichever source or thread an event comes from. A stream that only waits for a slot of its own `parFlatMap` doesn't count as paused.
- **Sources that can wait:** `fromSeq`, `fromIterator`, `fromResource`, and the `Rx.queue` family. `RxVar`, timers, and futures can't be held back, as today.
- **`parFlatMap` puts its own valve in front of its input.** It closes when all slots are busy, and also counts as closed while the outer valve is. Values from a source that can't wait are still queued.
- **On the JVM and Native, a paused source resumes on a pool thread.** The thread that frees a slot can be the shared timer thread, which must not do file reads. This costs about 5 us per element when all slots are busy.
- **A cancel closes a paused resource at once.** While a read is in progress, the reading thread still closes it.
- **Lean:** a single-threaded model of the resume order, with a proof that pausing never changes what a `flatMap` delivers. Races between threads are covered by stress tests, not by the model. Generated cases replay it on JVM, Scala.js, and Native.

Two PRs:

1. The valve, `parFlatMap`, and the Lean model.
2. The Node.js server and the fetch client use it, with the slow-client tests of `StreamBackpressureSpec` on Node.js. The limits leave the docs and the `uni` skill.

Out of scope: replacing the blocked threads of the Netty server. The valve makes it possible, so it becomes a follow-up item.

## Alternatives and Why Not?

- **A third answer next to `Continue` and `Stop`.** It reaches only the source that emitted. The outer source of a `flatMap` would need its own rule, in each operator.
- **Block the thread in `parFlatMap` on the JVM.** It deadlocks when the nested streams need the thread that is blocked.
- **Keep the order at the sources.** The first two versions did: one resumed the sources in one shared order, and the other let a source wait for the work that its last value started. Both still lost data when another source, such as a merged one, sent the next value. The second also ran nested `parFlatMap`s one at a time.
