# Clean up the follow-ups of the Rx end-limits change

## Goals

- Remove the internal `ResumableError`, so there is one `OnError` and its scaladoc is true.
- No override of `RxBlockingQueue.next` is silently ignored.
- `UUIDv7Test` does not fail on a slow machine.
- Know what #1269, with its review fixes, costs per event.

## Background

- `ResumableError` marked an error that its stream continues past. Since #1269 no `OnError` ends a stream, so the mark distinguishes nothing.
  - No operator reads it: the only reads are in its own companion (`like`, `toPublic`, `unapply`, `toTerminal`) and in `RxResumableErrorTest`.
  - It equals `OnError(e)`. Only a caller of an `RxRunner` instance can see it, through its class or `toString`.
- Since #1269 the runner reads a source with the internal `nextUnless`, because waking one cancelled reader needs that reader's `cancelled` flag.
  - Other sources keep the default, which calls `next`, so their overrides work.
  - `RxBlockingQueue` implements `nextUnless` directly, so a subclass that overrides `next` is bypassed. Before #1269 its `next` was called. No class in the repository extends `RxBlockingQueue`.
- `UUIDv7Generator.newUUIDv7()` uses the current millisecond as is, also when it must increment the random part.

## Design

Lane: Standard. Making a public method `final` is an API question, and no design has been approved.

- **Remove `ResumableError`.** Its uses become `OnError`. `run` and `runOnce` still turn an `OnError` into an `OnFailure`, in a private function of `RxRunner`.
  - `RxResumableErrorTest` becomes `RxOnErrorTest`. Only the checks of the mark go.
  - `2026-11-21-rx-resumable-error.md` and `2026-10-14-rx-completion-semantics.md` keep their history. The first gains an amendment, and its `adr/README.md` entry describes the result.
- **`RxBlockingQueue.next` becomes `final`** (JVM and Native). An override is a compile error instead of dead code. `add` and the other methods stay open.
  - Breaking for a subclass that overrides `next`. Transform what is read with operators (`queue.map(...)`). A custom `RxSource` also works, but it is woken by an added `OnError` unless it overrides `cancelNext`, so a blocking one with two readers can give the wake-up to the wrong reader.
  - A test checks that the override is rejected because the method is final, and that overriding `add` compiles. The wake-up and its tests do not change.
  - Recorded in `2026-10-27-rx-source-event-driven-pull.md`, which still says the loop calls `next`, with the custom `RxSource` limit.
- **The UUIDv7 test** reads the same clock before and after, and expects the timestamp in that closed range. It assumes only that the clock does not step back in between.
- **The benchmark** is the one of #1269, on the JVM: `flatMap`, `transformRx`, `recoverWith`, and an `RxQueue` read, at 1 and 8 threads, each thread with its own streams. 7914668b and this branch run in alternation on several JVMs. The PR body reports medians and their spread. A slowdown is reported, not fixed here.
- Not changed: when an input is unsubscribed after a nested failure, and the wait of an end for a value in delivery. The user accepted both in #1269.

## Alternatives and Why Not?

- **Honor the override: `nextUnless` calls `next`.** `next` cannot receive the reader's flag without a thread-local or a detection of overrides, and an override that does not call `super.next` could not be woken without a poison event in the shared queue.
- **Make the class `final`.** Also forbids subclasses that override only `add`, which work.
- **Only document it.** Leaves the silent bypass, although a compile error costs one word.
- **A larger UUID bound.** A slower machine would fail again.
