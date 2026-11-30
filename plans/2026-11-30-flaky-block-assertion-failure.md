# Report a failed assertion in `flaky { }` as skipped

## Goals

- A failed assertion thrown while a `flaky { ... }` block runs is reported as skipped, like a test tagged `Flaky`. Today it fails the test, so the block does not cover the failures it is mostly used for.

## Background

- `flaky` rethrows every `TestException` so that `skip`, `pending`, `cancel`, and `ignore` keep their status. `AssertionFailure` is also a `TestException`, so it was rethrown too.
- The `Flaky` tag already separates the two cases: it keeps the four control-flow statuses and reports everything else as skipped.
- `docs/core/unitest.md` already describes the fixed behavior. Open PR #1225 moves that page and describes the current one.

## Design

Lane: Express — a bug fix with a clear diagnosis and no always-gate area. The direction is already approved; merging is not.

- Skip on any failure except `TestSkipped`, `TestPending`, `TestCancelled`, and `TestIgnored`, which are rethrown.
- Known behavior change: some tests that fail today will be reported as skipped.
- Tests cover a failed assertion, another exception, a passing block, and the four control-flow statuses, on JVM, Scala.js, and Scala Native.
- Out of scope: a `Future` or `Rx` returned from the block still fails later, because the block is synchronous.
- `forAll` still fails on a `flaky` assertion, because it treats any exception as a failed sample. In a fuzz target the skip ends the run instead of recording a crash.
- If #1225 is still open, leave its branch alone and name the two places that need correcting in the PR. If it merged first, rebase and correct them here.

## Alternatives and Why Not?

- **Document the current behavior instead.** The block and the tag would keep disagreeing on synchronous failures, and a flaky assertion could not be wrapped.
