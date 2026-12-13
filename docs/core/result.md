# Result

`Result[A]` holds either a value or the `Throwable` that stopped it. It has the same method
names as [`Rx`](/rx/), so you can convert between the two.

```scala
import wvlet.uni.util.Result
```

`Result` lives in `uni-core` and is available on the JVM, Scala.js, and
Scala Native.

## When to use Result

Use `Result[A]` in a public API when callers must handle a failure as a value, such as from a
parser or an external lookup. Inside internal code, throw and catch exceptions.

| Situation                                              | Recommended type        |
|--------------------------------------------------------|-------------------------|
| Internal helper that can throw                         | Exceptions + `NonFatal` |
| Public API that distinguishes "failed" from "returned" | `Result[A]`             |
| Async stream that produces zero or more values         | `Rx[A]`                 |

## Constructing a result

`Result.apply` evaluates a block and wraps any non-fatal exception. Fatal errors, such as
`InterruptedException` and `VirtualMachineError`, are thrown as usual.

```scala
val parsed: Result[Int] = Result(Integer.parseInt("42"))
// Result.Success(42)

val failed: Result[Int] = Result(Integer.parseInt("not-a-number"))
// Result.Failure(java.lang.NumberFormatException: For input string: "not-a-number")
```

To build a `Result` from a value, an error, or another type, use these methods:

```scala
Result.success(1)                           // Result.Success(1)
Result.failure(new RuntimeException("no"))  // Result.Failure(...)

Result.fromTry(scala.util.Try("parse this".toInt))
Result.fromEither(Right[Throwable, Int](42))
Result.fromOption(Option.empty[Int], new NoSuchElementException("empty"))
```

## Composing results

`map`, `flatMap`, and `filter` turn an exception thrown inside the function into a `Failure`.

```scala
val r: Result[Int] =
  for
    a <- Result(Integer.parseInt("10"))
    b <- Result(Integer.parseInt("20"))
    if a + b > 0
  yield a + b
// Result.Success(30)
```

A `Failure` anywhere in the chain skips the rest of the chain.

## Handling failure

`recover` and `recoverWith` work as on `Rx`. They run only when the partial function matches the
error:

```scala
val recovered: Result[Int] =
  Result(Integer.parseInt("nope")).recover {
    case _: NumberFormatException => 0
  }
// Result.Success(0)

val retried: Result[Int] =
  Result.failure(new java.io.IOException("timeout")).recoverWith {
    case _: java.io.IOException => Result(42)
  }
// Result.Success(42)
```

`Result` also has these handlers:

```scala
Result.failure(boom).mapError(new IllegalStateException(_))  // rewrap
result.fold(onFailure = _.getMessage, onSuccess = _.toString)
result.getOrElse(0)
result.orElse(Result.success(0))
```

## Conversions

`Result` converts to the standard Scala types:

```scala
result.toOption     // Option[A] — Failure becomes None
result.toEither     // Either[Throwable, A]
result.toTry        // scala.util.Try[A]
result.get          // A; rethrows on Failure
```

## Rx interop

`Rx[A].materialize` turns each upstream event into a `Result[A]`. Errors arrive as values and
don't end the stream:

```scala
import wvlet.uni.rx.Rx

val events: Rx[Result[Int]] =
  Rx.exception[Int](new RuntimeException("boom")).materialize
// Emits Result.Failure(RuntimeException("boom"))
```

To convert a `Result` to an `Rx`, use `Rx.fromResult`, or `toRx` after you import `wvlet.uni.rx.*`:

```scala
import wvlet.uni.rx.*

val rx1: Rx[Int] = Rx.fromResult(Result.success(1))
val rx2: Rx[Int] = Result.success(1).toRx
```

`Result.Failure(e)` converts to an `Rx` that ends with `OnFailure(e)`.
