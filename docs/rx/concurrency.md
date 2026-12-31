# Rx concurrency

These types share state and coordinate work between `Rx` computations, in the style of
cats-effect. None of them blocks a thread, and all of them run on the JVM, Scala.js, and Scala
Native.

## RxRef

`RxRef` is an atomic reference that updates with compare-and-swap. Unlike `Rx.variable`, `RxRef`
emits no change events. Use `Rx.variable` when you need change notifications.

```scala
import wvlet.uni.rx.{Rx, RxRef}

val ref = RxRef(0)

// Basic get/set
ref.get           // Rx[Int]
ref.set(42)       // Rx[Unit]

// Atomic update
ref.update(_ + 1) // Rx[Unit] — retries on contention

// Get previous value while setting new
ref.getAndSet(10) // Rx[Int] — returns old value

// Get and update atomically
ref.getAndUpdate(_ * 2)  // Rx[Int] — returns old value
ref.updateAndGet(_ * 2)  // Rx[Int] — returns new value

// Atomic modify with result extraction
ref.modify { current =>
  val next = current + 1
  (next, s"was ${current}")  // (newState, result)
}  // Rx[String]

// Compare-and-set
ref.compareAndSet(expected = 10, newValue = 20)  // Rx[Boolean]

// Synchronous access (use with caution)
ref.unsafeGet  // Int
```

## RxDeferred

`RxDeferred` holds one value that arrives later. It starts empty, and you can complete it once.
Callers of `get` wait until the value is available, without blocking a thread.

```scala
import wvlet.uni.rx.{Rx, RxDeferred}

val deferred = RxDeferred[String]()

// Complete with a value (returns true on first completion)
deferred.complete("done")  // Rx[Boolean]

// Get the value (suspends until completed)
deferred.get  // Rx[String]

// Non-blocking check
deferred.tryGet      // Rx[Option[String]]
deferred.isCompleted // Rx[Boolean]

// Complete with an error
deferred.completeWithError(Exception("failed"))  // Rx[Boolean]
```

### Example: hand a result from a producer to a consumer

```scala
val result = RxDeferred[Int]()

// Producer
val producer = Rx.single(computeExpensiveResult()).flatMap(value => result.complete(value))

// Consumer (suspends until producer completes)
val consumer = result.get.map { value =>
  println(s"Got result: ${value}")
}
```

## RxFiber

`RxFiber` runs an `Rx` computation concurrently on an `RxScheduler`. A fiber costs much less than an
OS thread.

```scala
import wvlet.uni.rx.*

// Fork a computation
val fiber: Rx[RxFiber[Int]] = Rx.single {
  expensiveComputation()
}.start

// Wait for result
fiber.flatMap(_.join)  // Rx[Int]

// Cancel a fiber
fiber.flatMap(_.cancel)  // Rx[Unit]

// Non-blocking poll
fiber.flatMap(_.poll)  // Rx[Option[Try[Int]]]

// Check cancellation
fiber.flatMap(_.isCancelled)  // Rx[Boolean]
```

### Start a fiber

Use `evalOnBlocking` for file I/O, network calls, and other blocking work:

```scala
import wvlet.uni.rx.*

val computation = Rx.single(heavyWork())

// Fork to default scheduler
computation.start              // Rx[RxFiber[A]]

// Fork to a specific scheduler
computation.startOn(scheduler) // Rx[RxFiber[A]]

// Fire and forget
computation.startAndForget     // Rx[Unit]

// Run on blocking scheduler (for file/network I/O)
computation.evalOnBlocking     // Rx[A]
```

## RxSemaphore

`RxSemaphore` limits how many operations run at the same time, without blocking OS threads. Prefer
`withPermit` to manual `acquire` and `release`: it releases the permit exactly once, when the stream
ends, fails, or is cancelled.

```scala
import wvlet.uni.rx.RxSemaphore

// Create with 3 permits
val sem = RxSemaphore(3)

// Bracket pattern (recommended)
sem.withPermit {
  Rx.single(accessSharedResource())
}  // Rx[A] — acquire before, release at the end (also on an error or a cancel)

// Multiple permits
sem.withPermitN(2) {
  Rx.single(heavyOperation())
}

// Manual acquire/release
sem.acquire      // Rx[Unit] — suspends if no permits available
sem.release      // Rx[Unit]

// Non-blocking
sem.tryAcquire   // Rx[Boolean]

// Inspection
sem.available    // Rx[Long] — current available permits
sem.waiting      // Rx[Int] — number of waiting acquires
```

### Example: limit concurrent requests

```scala
import wvlet.uni.http.Request

val limiter = RxSemaphore(5) // Max 5 concurrent requests

// httpClient is an async client: Http.client.newAsyncClient
def fetchUrl(url: String): Rx[Option[String]] =
  limiter.withPermit {
    httpClient.send(Request.get(url)).map(_.contentAsString)
  }

// All URLs are fetched with at most 5 concurrent requests
val results: Rx[Seq[Option[String]]] = Rx.parallel.parTraverse(urls)(fetchUrl)
```

A stream of several values holds the permit until its last value.

## RxResource

`RxResource` pairs the acquisition of a resource with its release:

```scala
import wvlet.uni.rx.RxResource

val connection = RxResource.make(Rx.single(openConnection()))(c => Rx.single(c.close()))

val rows: Rx[Seq[String]] = connection.use { c =>
  Rx.single(c.query("select 1"))
}
```

- `use` releases the resource exactly once: when the stream of the body completes or fails, when the
  body throws, when the run is cancelled, or when the subscriber wants no more values, as with
  `take(1)` and `await`.
- Values reach the subscriber before the release, and the end of the stream after it. If the release
  fails, the stream ends with `OnFailure`. After a cancel, or once the subscriber has stopped, the
  error is logged as a warning.
- `fromAutoCloseable` calls `close()` for you. `flatMap` and `zip` combine resources and release them
  in reverse order.

To read a file or a connection one element at a time, use
[`Rx.fromResource`](./basics).

## Parallel operators

`RxParallel` (also reachable as `Rx.parallel`) and the extension methods from `wvlet.uni.rx.*` run several streams at once:

```scala
import wvlet.uni.rx.*

// Interleave the values of several streams; completes after all of them
Rx.fromSeq(Seq(1, 2)).merge(Rx.single(3))
Rx.parallel.merge(Seq(Rx.single(1), Rx.single(2), Rx.single(3)))

// Subscribe at most 2 nested streams at a time, and read the next value when one of them ends
Rx.fromSeq(1 to 10).parFlatMap(2)(i => Rx.single(i).evalOnBlocking)

// Run f on RxScheduler.default, at most 4 at a time; results arrive in completion order
Rx.fromSeq(1 to 10).parMapN(4)(i => i * 2)

// Collect results in input order
Rx.parallel.parTraverseN(4)(1 to 10)(i => Rx.single(i * 10)) // Rx[Seq[Int]]
Rx.parallel.race(Rx.single(1), Rx.single(2))                // first result wins
```

- `merge` and `parFlatMap` report the first error and cancel the other streams. If the downstream recovers with `recover`, only the failing stream ends.
- `take` and cancellation cancel every running stream. `parMapN` can't interrupt an `f` that has already started, so it drops that result.
- While all its streams are busy, `parFlatMap` stops reading `fromSeq`, `fromIterator`, `fromResource`, and queues. Values from an `RxVar` or a timer, which can't wait, are queued. On the JVM and Native, a paused source goes on from a pool thread.
- `parFlatMap` adds no threads. A nested stream runs where it is subscribed, so use an asynchronous stream, such as `evalOnBlocking`, `start`, or an HTTP call, to overlap work. `parMapN` does this for you.
- `race`, `parSequence`, `parTraverse`, and `parZip` run each computation as a fiber on `RxScheduler.default` and take its first value. `parSequence` fails with the first error and cancels the rest. `race` cancels the slower computations. All of them run on every platform, including Scala.js.

::: tip Plain blocking code
For code written with blocking calls rather than `Rx`, [`Fiber`](../control/fiber) gives `join`, `parMap`, `race`, and scopes on the JVM and Scala Native.
:::

## RxScheduler

`RxScheduler` runs Rx computations and timed tasks. Each platform has its own default.

```scala
import wvlet.uni.rx.RxScheduler

// Platform-dependent default scheduler
val default = RxScheduler.default

// Blocking I/O scheduler (virtual threads on the JVM)
val blocking = RxScheduler.blocking

// Custom parallelism
val custom = RxScheduler(parallelism = 4)

// Schedule delayed execution
val cancel = default.schedule(1000, java.util.concurrent.TimeUnit.MILLISECONDS) {
  println("delayed!")
}

// Periodic execution
val periodic = default.scheduleAtFixedRate(
  initialDelay = 0,
  period = 5000,
  unit = java.util.concurrent.TimeUnit.MILLISECONDS
) {
  println("tick")
}

// Cancel scheduled tasks
cancel.cancel
periodic.cancel
```

### Platform behavior

| Platform | Default scheduler | Blocking scheduler |
|----------|------------------|--------------------|
| JVM | Work-stealing thread pool | A virtual thread per task |
| Scala.js | Microtask queue | Same as the default. Scala.js has one thread |
| Scala Native | Fixed-size thread pool | Thread pool that grows as needed |
