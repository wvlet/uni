---
description: "Async tests in UniTest: return an Rx or a Future from a test body on the JVM, Scala.js, and Scala Native, and check for leaked Rx subscriptions."
---

# Async Tests

To test code that finishes later, such as an HTTP request, return an `Rx` from the test
body. UniTest runs it and reports its result on the JVM, Scala.js, and Scala Native. The
test needs no blocking `await`, so it runs unchanged in a browser. A test can also
[return a `Future`](#future).

## Rx

An `Rx` runs only when something subscribes to it. UniTest subscribes to the returned
`Rx`, waits for its first value, and then cancels the subscription:

```scala
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

class RxTest extends UniTest:
  test("map a value") {
    Rx.single(21).map { n =>
      n * 2 shouldBe 42
    }
  }

  test("use one result to get the next") {
    for
      a <- Rx.single(1)
      b <- Rx.single(a + 1)
    yield b shouldBe 2
  }

  test("expect a failure") {
    Rx.exception[Int](IllegalArgumentException("bad input"))
      .recover { case e: IllegalArgumentException => e.getMessage }
      .map { message =>
        message shouldBe "bad input"
      }
  }
```

- An `Rx` that is not the last expression of the body never runs, so its assertions are
  not checked.
- The test fails if the `Rx` ends with an exception. Use `recover` when you expect one.
- An `Rx` that completes without a value fails the test, because the assertions in its
  `map` or `flatMap` never ran. To test that a stream is empty, return
  `rx.lastOption.toRx` with an assertion on the `Option`.

### Checking every value of a stream

Only the first value reaches the assertion, so a test of a stream with several values
collects them first:

```scala
class RxStreamTest extends UniTest:
  test("check all values") {
    Rx.fromSeq(Seq(1, 2, 3))
      .map(_ * 10)
      .scan(Seq.empty[Int])(_ :+ _)
      .lastOption
      .toRx
      .map { values =>
        values shouldBe Some(Seq(10, 20, 30))
      }
  }
```

## Future

For code that returns a Scala `Future`, return the `Future`. The test passes when it
succeeds, and fails when the `Future` or an assertion inside it fails:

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

UniTest waits only for the value that the body returns. Combine several `Future`s with
`flatMap` or `Future.sequence`.

Tests of one suite run one at a time. The next test starts after the returned `Future` or
`Rx` ends, and [test arguments](./fixtures#design-integration) stay open until then.

## Rx subscription leaks

`assertNoRxLeaks` fails when its block leaves an Rx subscription active. An active
subscription is one that was not cancelled and did not end with `OnCompletion` or
`OnFailure`:

```scala test
test("cancels its binding") {
  val counter = wvlet.uni.rx.Rx.variable(0)
  assertNoRxLeaks {
    val c = counter.subscribe(v => info(v))
    c.cancel
  }
}
```

It tracks the subscriptions that the block starts on the test thread. See
[Finding Leaked Subscriptions](../rx/operators#finding-leaked-subscriptions).
