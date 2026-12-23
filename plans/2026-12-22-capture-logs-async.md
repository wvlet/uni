# Capture logs of asynchronous tests

## Goals

- A test that returns an `Rx` or `Future` can check the warnings its code logs, and keep them out of the test output.

## Background

- `captureLogs` ends when its block returns, so it refuses asynchronous blocks. On Scala.js, where tests can't block, warnings of failure tests couldn't be captured at all.

## Design

Lane: Express, a small addition to UniTest.

- `captureLogsAsync { rx or future }` returns an `Rx[CapturedLogs]`, which the test maps and returns.
- The capture opens on subscription and ends at the first value, like the test runner's own subscription. An `Rx` that ends without a value fails, so its assertions can't be skipped silently.
- A failure or cancellation prints the records, as in `captureLogs`.

## Alternatives and Why Not?

- **Let `captureLogs` accept an async block.** Its return type would depend on the block, and forgetting to return the result would drop the assertions.
- **Record every test and replay on failure only.** Hides the warnings of passing tests, but gives a test nothing to assert on.
