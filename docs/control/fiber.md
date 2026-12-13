# Fiber

`Fiber` runs plain blocking code concurrently and lets you wait for the result.
The body is ordinary Scala code with no effect type. It can call blocking APIs, such as the sync
HTTP client, JDBC, or file I/O.

```scala
import wvlet.uni.control.Fiber

def fetch(id: Int): String = ...   // any blocking call

val a = Fiber { fetch(1) }         // starts now
val b = Fiber { fetch(2) }
val (x, y) = (a.join(), b.join())  // waits; rethrows the body's exception
```

`Fiber` runs on the JVM and Scala Native. Scala.js has a single thread, so a blocking `join()`
can't wait there. Use [`RxFiber`](../rx/concurrency#rxfiber) and `Rx.parallel` instead.

## Threads

Fibers run on `RxScheduler.blocking`, never on the compute pool `RxScheduler.default`:

| Platform | Each running fiber is |
|----------|-----------------------|
| JVM, JDK 24 and later | A virtual thread, so thousands of blocked fibers are cheap |
| JVM, JDK 17 to 23 | A pooled platform thread |
| Scala Native | A pooled OS thread |

## Running many at once

```scala
// Results in input order, at most 16 running at a time
val pages = Fiber.parMap(urls, maxConcurrency = 16)(fetch)

// Two different computations
val (user, orders) = Fiber.par(loadUser(id), loadOrders(id))

// The first to succeed wins; the others are cancelled
val fastest = Fiber.race(fetchFromPrimary(), fetchFromReplica())
```

- `parMap` requires `maxConcurrency`. At most `maxConcurrency` bodies run at once.
- `par` and `parMap` stop at the first failure. They cancel the rest and rethrow the failure.
- `race` fails only when every body fails. It rethrows the last failure, with the
  others attached as suppressed exceptions. `race(bodies: Seq[() => A])` takes
  any number of bodies.

## Scopes

`Fiber.scope` groups fibers so that none outlives the block:

```scala
Fiber.scope { s =>
  val a = s.fork(fetch(1))
  val b = s.fork(fetch(2))
  a.join() + b.join()
}
```

- `scope` returns only after every fork has finished.
- The first fork that fails cancels the others, and `scope` rethrows its exception.
- If the block itself throws, `scope` cancels the forks.
- Cancelling a fiber that is waiting in a `scope` cancels that scope's forks.
- `fork` on a scope that has already returned throws `IllegalStateException`.

`par`, `parMap`, and `race` follow the same rules.

## Cancellation

`fiber.cancel()` interrupts the fiber's thread. After that, `join()` throws
`FiberCancelledException`, even if the body caught the interrupt and returned a
value. Cancelling a fiber that already finished does nothing.

An interrupt stops `Thread.sleep`, `join`, the JDK `HttpClient`, NIO channels,
and socket reads on virtual threads. It doesn't stop these calls:

- FFI calls, such as Scala Native's curl HTTP client or a native database driver
- JDBC calls, or platform-thread socket reads before JDK 24

For those, register a hook that aborts the call. It runs on the thread that calls
`cancel()`:

```scala
Fiber {
  val stmt = conn.createStatement()
  Fiber.onCancel(() => stmt.cancel())
  stmt.executeQuery(sql)
}
```

In a CPU-bound loop, check for cancellation yourself:

```scala
Fiber {
  for chunk <- chunks do
    Fiber.checkCancelled()   // throws FiberCancelledException once cancelled
    process(chunk)
}
```

## Choose Fiber, RxFiber, or BackgroundTask

| Use | When |
|-----|------|
| `Fiber` | Plain blocking code on the JVM or Native: fan out calls, wait for results |
| [`RxFiber`](../rx/concurrency#rxfiber) | Code written as `Rx` pipelines, or code that must also run on Scala.js |
| [`BackgroundTask`](./background-task) | One long worker that reports progress, on every platform |

`BackgroundTask` keeps a platform thread for each task. Use it for work that blocks inside native
code, such as a DuckDB query.
