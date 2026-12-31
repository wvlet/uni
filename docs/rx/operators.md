# Stream operators

Operators transform, combine, time, and cache `Rx` streams. For what each operator emits and when
it ends, see [Stream events](./events).

## Transformation

### map

Transform each value:

```scala
import wvlet.uni.rx.Rx

val numbers = Rx.fromSeq(1 to 10)
val doubled = numbers.map(_ * 2)
```

### flatMap

Transform to another stream:

```scala
val expanded = numbers.flatMap(n => Rx.fromSeq(1 to n))
```

### filter

Keep matching values:

```scala
val evens = numbers.filter(_ % 2 == 0)
```

### transform

Handle both success and failure:

```scala
import scala.util.{Failure, Success}

val handled = stream.transform {
  case Success(v) => processValue(v)
  case Failure(e) => handleError(e)
}
```

## Combine streams

### zip

Combine when both emit (waits for pairs):

```scala
val a = Rx.fromSeq(1 to 3)
val b = Rx.sequence("a", "b", "c")

a.zip(b).subscribe { (num, letter) =>
  println(s"${num}-${letter}")
}
// 1-a, 2-b, 3-c
```

### join

Combine on any change (latest values):

```scala
val x = Rx.variable(1)
val y = Rx.variable(2)

x.join(y).subscribe { (a, b) =>
  println(s"${a} + ${b} = ${a + b}")
}

x := 10  // Prints: 10 + 2 = 12
y := 20  // Prints: 10 + 20 = 30
```

### concat

Chain streams sequentially:

```scala
val first = Rx.fromSeq(1 to 3)
val second = Rx.fromSeq(4 to 6)

first.concat(second).subscribe(println)
// 1, 2, 3, 4, 5, 6
```

## Handle errors

### recover

Replace errors with values:

```scala
val safe = risky.recover {
  case _: NetworkError => defaultValue
}
```

### recoverWith

Replace errors with another stream:

```scala
val withFallback = primary.recoverWith {
  case _: NetworkError => fallbackStream
}
```

Inside `flatMap`, a failed inner stream ends the `flatMap`. To keep going, put `recover` on the
inner stream.

<UiGallery story="rx-errors/terminal" embed height="500px" />

### transformFailure

Transform specific errors:

```scala
import java.io.IOException

val mapped = stream.transformFailure {
  case e: IOException => NetworkException(e)
}
```

## Flow control

### take

Limit emissions:

```scala
val first5 = stream.take(5)
```

### throttleFirst

Emit first in time window:

```scala
import java.util.concurrent.TimeUnit

// Prevent double-clicks
val throttled = clicks.throttleFirst(500, TimeUnit.MILLISECONDS)
```

### throttleLast / sample

Emit the last value in each time window. A window without a new value emits nothing. A new value is
emitted even when it equals the previous one:

```scala
val sampled = stream.sample(100, TimeUnit.MILLISECONDS)
```

### debounce

Emit the last value once the stream has been quiet for the given time. Each new
value restarts the wait, so a burst yields one value after it ends:

```scala
// Search after typing stops. flatMap cancels the search of an older query
val results = query.debounce(300, TimeUnit.MILLISECONDS).flatMap(q => search(q))
```

Use `throttleLast` to also emit during a long burst.

Click the button to see all three on a timeline:

<UiGallery story="rx-time/throttle" embed height="460px" />

With `flatMap`, `debounce` gives search as you type:

<UiGallery story="rx-async/debounce" embed height="420px" />

### timeout

Fail if no event arrives in time. The stream ends with `OnFailure(Rx.TimeoutException)`, and its
source is cancelled:

```scala
val withTimeout = stream.timeout(5, TimeUnit.SECONDS)
```

Use `recover` or `recoverWith` for a fallback. Inside `flatMap` or `parFlatMap`, recover in the
nested stream, so one timed-out request doesn't end the whole stream:

```scala
val replies = requests.flatMap { r =>
  send(r).timeout(5, TimeUnit.SECONDS).recoverWith { case _: Rx.TimeoutException => cachedReply(r) }
}
```

### sampleFrame

Emit at most one value per frame, the last one of the frame. In a browser a
frame is a `requestAnimationFrame` callback, so a burst of updates renders once:

```scala
val position = pointer.sampleFrame
```

`Rx.everyFrame` emits the frame number (0, 1, 2, ...) on every frame, and
`Rx.nextFrame` emits `()` once on the next frame. Outside a browser a frame is a
16 ms timer.

Send a burst of updates to compare it with `throttleLast`:

<UiGallery story="rx-time/frame" embed height="420px" />

## Test time operators

The time operators (`Rx.interval`, `Rx.timer`, `throttleFirst`, `throttleLast`,
`sample`, `debounce`, `timeout`) read the clock from a `given RxTimeProvider`, and the frame
operators from a `given RxFrameProvider`. Put a manual one in scope and move
time by hand. Due tasks run on the calling thread, so the test needs no sleeps:

```scala
import wvlet.uni.rx.*

given time: ManualTimeProvider = RxTimeProvider.manual()

val ticks = Seq.newBuilder[Long]
Rx.interval(100, TimeUnit.MILLISECONDS).take(3).run(ticks += _)
time.advance(300, TimeUnit.MILLISECONDS)
ticks.result() // Seq(100, 100, 100)

given frames: ManualFrameProvider = RxFrameProvider.manual()
val counter = Rx.variable(0)
val out     = Seq.newBuilder[Int]
counter.sampleFrame.subscribe(out += _)
counter := 1
counter := 2
frames.advanceFrame() // out: Seq(2)
```

The provider is captured when the operator is built.

## Finding leaked subscriptions

`RxTracker` records the subscriptions that are still active: neither cancelled
nor ended by `OnCompletion` / `OnFailure`. A `subscribe` keeps running until it is
cancelled, so a binding that nobody cancels shows up here:

```scala
val tracker = RxTracker()
val subscription = tracker.trace {
  counter.map(_ * 2).subscribe(render)
}
tracker.activeSubscriptions // Seq(RxSubscription(#1 runContinuously MapOp at MyView.scala:12))
subscription.cancel
tracker.activeCount         // 0
```

`trace` tracks what its block starts on the current thread. To watch the whole
process, for example from a debug panel, use `RxTracker.startGlobal()` and
`RxTracker.stopGlobal()`. In a `UniTest`,
`assertNoRxLeaks { ... }` fails when its block leaves a subscription active.

<UiGallery story="rx-lifecycle/tracker" embed height="440px" />

## Caching

### cache

Keep the last value, so a new subscriber gets it at once while the stream runs again:

```scala
val cached = expensive.cache

cached.subscribe(println)  // Computes
cached.subscribe(println)  // Emits the cached value first, then computes again
```

### expireAfterWrite

Stop emitting the cached value once it is older than a time limit:

```scala
val ttlCache = stream.cache.expireAfterWrite(5, TimeUnit.MINUTES)
```

## Side effects

### tap

Observe without modifying:

```scala
val logged = stream.tap(v => logger.debug(s"Value: ${v}"))
```

### tapOnFailure

Observe only errors:

```scala
val failuresLogged = stream.tapOnFailure { e =>
  logger.error("Error occurred", e)
}
```

### onCancel

Run cleanup when a subscriber cancels before the stream ends, such as aborting a request or telling a
server to stop. It runs at most once per subscription, and not when the stream completes or fails by
itself. `take(n)` cancels its upstream, so it runs `onCancel` too:

```scala
val c = stream.onCancel(logger.info("The subscriber left")).subscribe()
c.cancel // logs "The subscriber left"
```

## Starting values

### startWith

Prepend a value:

```scala
val withDefault = stream.startWith(0)
```

## Aggregation

### scan

Emit a running value, `f(acc, a)`, for each upstream value, starting from `init`. `init` itself
isn't emitted. Add `startWith(init)` when you need it. Each subscription keeps its own
accumulator:

```scala
Rx.fromSeq(Seq(1, 2, 3)).scan(0)(_ + _) // 1, 3, 6
```

### changes

Emit the first value, then skip each value that equals the previous one. An `RxVar` already skips an equal value, but an `Rx`
derived from it emits on every change of its source:

```scala
state.map(_.title).changes // only when the title changes
state.changesBy(_.id)      // compares a key, emits the whole value
```

A value is emitted again after a different one: `1, 1, 2, 1` becomes `1, 2, 1`.

Press the buttons to compare a derived name with and without `changes`:

<UiGallery story="rx-values/changes" embed height="420px" />

### split

Split an `Rx[Seq[A]]` into one `Rx` per key, so each item can follow its own changes:

```scala
case class Message(id: String, text: String)

val messages = Rx.variable(Seq(Message("1", "hi")))
val rows: Rx[Seq[(String, Rx[Message])]] = messages.split(_.id)
```

The list emits only when keys are added, removed, or reordered. A changed item under a kept key
goes to that key's `Rx`. That `Rx` stays the same instance while the key stays in the list. A
repeated key keeps only its first item.

In uni-dom, `each(messages.split(_.id))(_._1)((id, current) => li(current.map(_.text)))`
renders each row once and updates it in place.

### lastOption

Get the last value as Option:

```scala
import wvlet.uni.rx.RxOption

val last: RxOption[Int] = stream.lastOption
```

### toSeq (JVM and Native)

Wait for the end of the stream, and collect all values. The first error is thrown. A stream that
doesn't end, such as an `Rx.variable`, blocks forever:

```scala
val all: Seq[Int] = Rx.fromSeq(1 to 10).toSeq
```
