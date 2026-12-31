# Rx: reactive streams and concurrency

`wvlet.uni.rx` runs on JVM, Scala.js, and Scala Native. The blocking helpers
`rx.await` and `rx.toSeq` exist only on JVM and Native; on Scala.js they throw
`UnsupportedOperationException`. In a `UniTest`, return the `Rx` from the test
body instead of awaiting it (see [testing.md](testing.md)).

Full reference: https://wvlet.org/uni/rx/events.md, https://wvlet.org/uni/rx/operators.md, and
https://wvlet.org/uni/rx/concurrency.md

## Sources and running

```scala
import wvlet.uni.rx.{Cancelable, Rx}
import java.util.concurrent.TimeUnit

val one   = Rx.single { 40 + 2 }           // lazy, evaluated per run
val many  = Rx.fromSeq(1 to 5)             // also Rx.sequence(1, 2, 3), Rx.empty[Int]
val lazily = Rx.fromIterator(Iterator.from(1).take(5)) // reads each element after the one before was handled
val lines  = Rx.fromResource(scala.io.Source.fromFile("data.txt"))(_.getLines()) // and closes the file
val err   = Rx.exception[Int](IllegalStateException("boom"))
val ticks = Rx.interval(100, TimeUnit.MILLISECONDS).take(3) // 3 ticks, then completes

val counter = Rx.variable(0)               // RxVar: holds a value, never completes
counter := 1
counter.update(_ + 1)                      // counter.get == 2

val queue = Rx.queue[String]()             // push-based source
queue.put("a")                             // not queue.add(...): add takes an RxEvent
queue.stop()                               // completes the stream

val c: Cancelable = many.map(_ * 2).run { v => println(v) } // stops at completion or error
c.cancel                                    // stop early
val sub = counter.subscribe { v => println(v) } // keeps running across updates
sub.cancel

val two: Int = one.map(_ / 21).await       // JVM/Native only: first value
val all: Seq[Int] = many.toSeq             // JVM/Native only: waits for the end
```

`toSeq` blocks until the stream ends, and forever on one that doesn't end, such as an
`RxVar`. Use `await` for the first value, or return the `Rx` from a test body.

- `Rx(v)` and `Rx { ... }` (deprecated) are `Rx.variable(v)`: the argument is evaluated
  immediately and the result never completes. For a deferred computation use
  `Rx.single { ... }`.
- `Rx.interval` emits the milliseconds elapsed since the previous tick, not a
  counter; `Rx.timer(n, unit)` emits `0L` once.
- `Rx.future(f)` needs a `given ExecutionContext`.

## Derived state

```scala
val price    = Rx.variable(10)
val quantity = Rx.variable(1)
val total    = Rx.computed(price, quantity)(_ * _) // cached, and shared by its subscribers

quantity := 3
total.get        // 30

// What changes together goes in one variable
case class Order(price: Int = 10, quantity: Int = 1)
val order = Rx.variable(Order())
val cost  = Rx.computed(order)(o => o.price * o.quantity)
order.update(_.copy(price = 20, quantity = 3)) // cost emits 60 once
```

- List every input (`RxVar`, `RxOptionVar`, or another computed). The function only computes:
  writing state or reading unlisted state throws `RxStateException`.
- Use `computed` for state and `join` for event streams. Subscribers never see a mix of old and new
  inputs, and there is nothing to dispose of.
- Combine values derived from the same variable with `computed`.

## Events

A stream emits `OnNext(v)` values and `OnError(e)` errors it continues past (a throwing
`map`), then at most one end: `OnCompletion` (a case object, with no value) or `OnFailure(e)` (a
failed source such as `Rx.exception`, a failed `Rx.future`, `RxVar.setException`). Both ends
extend `OnEnd`. `RxRunner.run` stops at the first error and delivers it as `OnFailure(e)`:

```scala
import wvlet.uni.rx.{OnCompletion, OnFailure, OnNext, RxRunner}

RxRunner.run(many) {
  case OnNext(v)    => println(v)
  case OnCompletion => println("done")
  case OnFailure(e) => println(s"failed: ${e.getMessage}")
}
```

`RxRunner.runContinuously` also delivers `OnError` and keeps going. `subscribe(f)` gives `f`
values only and logs an unhandled error as a warning instead of throwing it; handle errors with
`recover` or `tapOnFailure`. For the last value use `lastOption`, not the end event.

## Operators

```scala
import wvlet.uni.rx.Rx
import java.util.concurrent.TimeUnit

val nums = Rx.fromSeq(1 to 10)

nums.map(_ * 2)
nums.filter(_ % 2 == 0)                    // also: when, withFilter
nums.flatMap(n => Rx.fromSeq(Seq(n, n)))   // a new input cancels the nested stream still running
nums.take(3)                               // completes after the 3rd value
nums.zip(Rx.fromSeq(Seq("a", "b")))        // pairs: (1,a), (2,b)
Rx.variable(1).join(Rx.variable("x"))      // latest of each on any change
nums.concat(Rx.single(11))
nums.startWith(0)
nums.lastOption                            // RxOption[Int]
nums.scan(0)(_ + _)                        // running sum: 1, 3, 6, ... (init isn't emitted)
nums.changes                  // skips a value equal to the previous one; also changesBy(key)
nums.tap(v => println(v))                  // also tapOn, tapOnFailure
nums.onCancel(println("cancelled"))        // runs only if a subscriber cancels early
nums.cache                                 // RxCache: replays the last value
nums.timeout(5, TimeUnit.SECONDS)          // fails with Rx.TimeoutException
nums.throttleFirst(500)                    // also throttleLast / sample (milliseconds by default)
nums.debounce(300)                         // the last value once no value came for 300 ms (e.g., typing stopped)
nums.sampleFrame                           // last value per frame (requestAnimationFrame in a browser)

Rx.exception[Int](IllegalStateException("x")).recover { case _: IllegalStateException => 0 }
Rx.exception[Int](IllegalStateException("x")).recoverWith { case _ => Rx.single(0) }
nums.transformFailure { case e: IllegalStateException => IllegalArgumentException(e) }
nums.transform {                           // Try[A] => B
  case scala.util.Success(v) => v
  case scala.util.Failure(_) => -1
}
```

`split` turns a list into one stable `Rx` per key. The list emits only when the
keys change; a changed item goes to its key's `Rx`, which completes when the key
leaves, the upstream completes, or the subscription is cancelled:

```scala
case class Message(id: String, text: String)

val messages = Rx.variable(Seq(Message("1", "hi")))
val rows: Rx[Seq[(String, Rx[Message])]] = messages.split(_.id)
```

Time operators (`interval`, `timer`, `throttleFirst`, `throttleLast`, `sample`,
`debounce`, `timeout`) take a `given RxTimeProvider`; frame operators (`sampleFrame`,
`Rx.everyFrame`, `Rx.nextFrame`) take a `given RxFrameProvider`. Tests drive time
by hand instead of sleeping:

```scala
import wvlet.uni.rx.{ManualTimeProvider, Rx, RxTimeProvider}
import java.util.concurrent.TimeUnit

def ticksAfter300ms: Seq[Long] =
  given time: ManualTimeProvider = RxTimeProvider.manual()
  val ticks = Seq.newBuilder[Long]
  Rx.interval(100, TimeUnit.MILLISECONDS).take(3).run(ticks += _)
  time.advance(300, TimeUnit.MILLISECONDS) // runs the ticks on this thread
  ticks.result()                           // Seq(100, 100, 100)
```

`RxTracker().trace { ... }` records the subscriptions a block leaves active
(`activeSubscriptions`, each with an `origin` stack frame);
`RxTracker.startGlobal()` watches the whole process. In a `UniTest`,
`assertNoRxLeaks { ... }` fails when a subscription that its block started on
this thread is still active (not ended or cancelled) when the block returns.

Completion is terminal: `filter` does not complete on a rejected value,
`flatMap` completes only after its nested stream, and `take(n)` cancels its
upstream after the nth value.

## Concurrency primitives

`RxRef`, `RxDeferred`, `RxSemaphore`, `RxBoundedQueue`, fibers, and `RxParallel`
are in the `uni` module (not `uni-core`). Every operation returns an `Rx`, and nothing
happens until it runs, except that `RxBoundedQueue.offer` and `take` act at the call
when they don't have to wait, so call them inside `flatMap`.

```scala
import wvlet.uni.rx.*

val ref = RxRef(0)                         // atomic cell, no change events
ref.update(_ + 1)                          // Rx[Unit]
ref.modify(n => (n + 1, s"was ${n}"))      // Rx[String]

val d = RxDeferred[String]()               // completes once
val waiter: Rx[String] = d.get             // suspends until completed
d.complete("done")                         // Rx[Boolean], true the first time

val sem = RxSemaphore(2)
def limited(i: Int): Rx[Int] = sem.withPermit(Rx.single(i * 10)) // releases once: at the end, on error, or on cancel

val q = RxBoundedQueue[Int](capacity = 16) // offer waits when full, take when empty
q.offer(1).flatMap(_ => q.take)            // Rx[Int]

val fiber = Rx.single(21 * 2).start        // Rx[RxFiber[Int]] on RxScheduler.default
fiber.flatMap(_.join)                      // Rx[Int]; also cancel, poll
Rx.single(42).evalOnBlocking               // run blocking I/O on RxScheduler.blocking

Rx.parallel.parTraverseN(4)(1 to 10)(limited) // Rx[Seq[Int]], order kept (Rx.parallel is RxParallel)
Rx.parallel.race(Rx.single(1), Rx.single(2))  // first to finish wins

Rx.fromSeq(1 to 10).parMapN(4)(_ * 2)         // f on RxScheduler.default, completion order
Rx.fromSeq(1 to 3).parFlatMap(2)(i => Rx.fromSeq(Seq(i, i * 10))) // <= 2 nested streams at once; the input waits
Rx.fromSeq(Seq(1, 2)).merge(Rx.single(3))     // interleaved; completes after both

val res = RxResource.make(Rx.single("conn"))(c => Rx.single(println(s"close ${c}")))
res.use(c => Rx.single(c.length))          // release runs once, after use: at the end, even on error or cancel
```

A fiber takes the first value of its `Rx`; an `Rx` that completes empty fails
the fiber with `IllegalStateException`.

## Fiber: plain blocking code

`wvlet.uni.control.Fiber` (JVM and Scala Native, not Scala.js) runs ordinary blocking
code concurrently, with no `Rx`. Fibers run on `RxScheduler.blocking`: virtual threads
on the JVM, pooled OS threads on Native.

```scala
import wvlet.uni.control.Fiber

def load(i: Int): Int = i * 10                 // stands in for a blocking call

val f = Fiber { load(1) }                      // starts now
f.join()                                       // 10; rethrows the body's exception
Fiber.parMap(1 to 100, maxConcurrency = 8)(load) // input order, <= 8 at a time
Fiber.par(load(1), load(2))                    // (10, 20)
Fiber.race(load(1), load(2))                   // first success; cancels the other
Fiber.scope { s =>                             // no fork outlives the block;
  val a = s.fork(load(1))                      // a failure cancels the others
  val b = s.fork(load(2))
  a.join() + b.join()
}
```

`f.cancel()` interrupts the thread; `join()` then throws `FiberCancelledException`.
For calls an interrupt can't stop (JDBC, FFI), register `Fiber.onCancel(() => stmt.cancel())`
inside the body; CPU loops call `Fiber.checkCancelled()`.
