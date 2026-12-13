---
description: "Test error paths in UniTest without noisy output: captureLogs, captureStdout, and captureStderr."
---

# Testing Error Paths

Code that fails on purpose in a test often logs a warning with a stack trace. Wrap the code in `captureLogs` to keep those records out of the test output and to check that they were logged:

```scala test
import wvlet.uni.log.LogSupport

class Importer extends LogSupport:
  def parse(line: String): Option[Int] =
    val n = line.toIntOption
    if n.isEmpty then
      warn(s"Skipping an invalid line: ${line}")
    n

test("skip invalid lines with a warning") {
  val logs = captureLogs {
    Importer().parse("abc") shouldBe None
  }
  logs.warnings shouldContain "Skipping an invalid line: abc"
}
```

`captureLogs` returns a `CapturedLogs`:

| Member | Content |
|--------|---------|
| `warnings` | Messages of WARN records, one per line |
| `errors` | Messages of ERROR records, one per line |
| `messages` | Messages of all records, one per line |
| `records` | The `LogRecord`s, for checks on level, logger name, or cause |

A record with an exception adds a line with the exception, so `logs.warnings shouldContain "boom"` also matches the exception message.

`captureLogs` captures these records:

- Records from the thread that runs the block.
- Records from threads that run no test suite, such as a server's worker threads and `Future` pools. A test that sends a failing request to its own server captures the server's warnings.
- Records at or above the logger's level. `captureLogs` does not change log levels.

It leaves out records from threads that run another suite, so suites that run in parallel keep their own output. `captureLogs[A] { ... }` captures only the logger of `A` and its children. Use it for long blocks, so that records of unrelated code stay visible.

If the block throws, `captureLogs` prints the captured records. The block must be synchronous. A block that returns a `Future` or `Rx` fails, because the async code would run after the capture ends.

`captureStdout` and `captureStderr` return what the block printed to `Console.out` and `Console.err`:

```scala test
test("print a greeting") {
  val out = captureStdout {
    println("hello")
  }
  out shouldBe s"hello${System.lineSeparator()}"
}
```

They redirect Scala's `Console` for the current thread and the threads it starts. They capture `println`, but not output that Java code writes to `System.out` or `System.err` directly.
