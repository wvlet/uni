---
description: Async tests in UniTest — return a Future or an Rx from a test body on the JVM, Scala.js, and Scala Native, and check for leaked Rx subscriptions.
---

# Async Tests

Some code finishes later than the call that starts it: an HTTP request, a database
query, or work on another thread. In Scala, such code often returns a `Future`, a
value that is not there yet. This makes testing tricky, because a test body can reach
its end before the result arrives, and an assertion that runs after that is too late
to fail the test.

To test such code, return the `Future` or the `Rx` (Uni's stream type) from the test
body. UniTest waits for it and reports its result on the JVM, Scala.js, and Scala Native,
so a test needs no blocking `await` and runs unchanged in a browser.

## Future

The test passes when the returned `Future` succeeds, and fails when the `Future` or
an assertion inside it fails:

```scala
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import wvlet.uni.test.UniTest

class FutureTest extends UniTest:
  test("double a value later") {
    Future(21).map { n =>
      n * 2 shouldBe 42
    }
  }
```

To use several results, chain them with `for`:

```scala
class FutureChainTest extends UniTest:
  test("use one result to get the next") {
    for
      a <- Future(1)
      b <- Future(a + 1)
    yield b shouldBe 2
  }
```

To check that a `Future` fails, turn its exception into a value with `failed`:

```scala
class FutureFailureTest extends UniTest:
  test("reject bad input") {
    Future[Int](throw IllegalArgumentException("bad input")).failed.map { e =>
      e shouldMatch { case _: IllegalArgumentException => }
    }
  }
```

Only the value the body returns is awaited. A `Future` that is not the last
expression of the body is not, so combine several with `flatMap` or
`Future.sequence`.

## Rx

A returned `Rx` runs until its first value, and then its subscription is cancelled:

```scala
import wvlet.uni.rx.Rx

class RxTest extends UniTest:
  test("map a value") {
    Rx.single(21).map { n =>
      n * 2 shouldBe 42
    }
  }
```

An `Rx` that completes without a value fails the test, because the assertions in
its `map` or `flatMap` never ran. To test that a stream is empty, return
`rx.lastOption.toRx` with an assertion on the `Option`.

Tests of one suite run one at a time, so the next test starts after the returned
`Future` or `Rx` ends. Objects passed as [test arguments](./fixtures#design-integration)
stay open until then.

## Rx Subscription Leaks

`assertNoRxLeaks` fails when its block leaves an Rx subscription active, one
that was neither cancelled nor ended with `OnCompletion` / `OnFailure`:

```scala test
test("cancels its binding") {
  val counter = wvlet.uni.rx.Rx.variable(0)
  assertNoRxLeaks {
    val c = counter.subscribe(v => println(v))
    c.cancel
  }
}
```

It tracks the subscriptions the block starts on the test thread. See
[Finding Leaked Subscriptions](../rx/operators#finding-leaked-subscriptions).
