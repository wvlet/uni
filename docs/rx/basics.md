# Rx basics

An `Rx` stream emits values over time. A variable holds state and emits each change to its
subscribers.

## Create a stream

### Single value

```scala
import wvlet.uni.rx.Rx

// Immediate value
val single = Rx.single(42)

// Lazy evaluation
val deferred = Rx.single {
  println("Computing...")
  expensiveComputation()
}
```

### From a sequence

```scala
val numbers = Rx.fromSeq(1 to 10)
val items = Rx.sequence("a", "b", "c")
```

### From an iterator or a file

`Rx.fromIterator` reads the next element only after the subscriber has handled the one before, so
the data never has to fit in memory. `Rx.fromSeq` copies its input to a list first. For an iterator
over a file or a connection, use `Rx.fromResource`, which also closes it:

```scala
val ids   = Rx.fromIterator(Iterator.from(1).map(i => s"id-${i}"))
val lines = Rx.fromResource(scala.io.Source.fromFile("access.log"))(_.getLines())
```

Each subscription opens the file again, and closes it when the stream ends, when the subscription is
cancelled, or when the subscriber wants no more elements, as with `take(n)`.

### Empty stream

```scala
val empty = Rx.empty[Int]
```

### From a Try

```scala
import scala.util.{Success, Failure}

val fromSuccess = Rx.fromTry(Success(42))
val fromFailure = Rx.fromTry(Failure(Exception("error")))
```

### From a Future

```scala
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global

val fromFuture = Rx.future(Future {
  Thread.sleep(100)
  "result"
})
```

## Variables

### Create a variable

```scala
val counter = Rx.variable(0)
val name = Rx.variable("Alice")
```

### Update a variable

```scala
counter := 5        // Set to 5
counter.update(_ + 1) // Increment
```

### Subscribe to changes

```scala
counter.subscribe { value =>
  println(s"Counter is now: ${value}")
}

counter := 1  // Prints: Counter is now: 1
counter := 2  // Prints: Counter is now: 2
```

## Derived state

`Rx.computed` derives a value from variables and other computed values. You list its inputs. Its
function runs once per change, however many subscribers there are:

```scala
val price    = Rx.variable(10)
val quantity = Rx.variable(1)
val total    = Rx.computed(price, quantity)(_ * _)

total.get // 10
total.subscribe(t => info(s"Total: ${t}"))
```

A subscriber receives a value when it differs from the last one. It never sees a mix of old and new
inputs. A computed value holds no subscription of its own, so you have nothing to dispose of.

The function must only compute. If it writes state, or reads state that isn't listed, it throws
`RxStateException` to the caller of `get` or to the code that wrote the input.

Equality (`==`) decides whether a value changed, so keep state immutable.

### State that changes together

Keep such state in one variable. An update is one value, so subscribers see the fields change
together:

```scala reset
case class Order(price: Int = 10, quantity: Int = 1)

val order = Rx.variable(Order())
val total = Rx.computed(order)(o => o.price * o.quantity)

order.update(_.copy(price = 20, quantity = 3)) // total emits 60 once
```

`Rx.computed` reads its inputs together, so it can also combine values derived from the same
variable. Subscribers run in the order they subscribed, so an outer DOM section updates before the
sections inside it.

Use `computed` for state, which always has a current value. Use `join` to combine event streams.

## Subscribe to a stream

### Subscribe

```scala
val cancelable = Rx.fromSeq(1 to 5).subscribe { value =>
  println(value)
}
```

### Cancel a subscription

```scala reset
val cancelable = stream.subscribe(println)

// Later...
cancelable.cancel
```

### Run to completion

```scala
// Run and handle each value
stream.run { value =>
  processValue(value)
}
```

### Await the result (JVM and Native)

```scala
val result = Rx.single(computeValue()).await
```

## Stream events

A stream emits values as `OnNext` and reports errors that it continues past as `OnError`. It ends
at most once, with `OnCompletion` or `OnFailure`. [Stream events](./events) has the rules, event
traces of common streams, and what each way of running a stream delivers.

## Timers and intervals

### One-time delay

```scala
import java.util.concurrent.TimeUnit

// Emit after 1 second
val delayed = Rx.timer(1, TimeUnit.SECONDS)
delayed.subscribe(_ => println("Timer fired!"))
```

### Periodic interval

```scala
// Emit every 500ms: each tick is the milliseconds since the previous one
val ticker = Rx.interval(500, TimeUnit.MILLISECONDS)
  .take(10)  // Limit to 10 emissions
  .subscribe(ms => println(s"Tick after ${ms} ms"))
```

When a variable feeds `flatMap`, each new value cancels the inner stream that is still running.
Only the newest request answers:

<UiGallery story="rx-async/switch" embed height="460px" />

## Option streams

### Create an RxOption

```scala
val maybeValue = Rx.option(Some(42))
val noValue = Rx.none
```

### Convert to an RxOption

```scala
val optionStream = Rx.variable[Option[Int]](None).toOption
```

## Queues

`Rx.queue` lets you push values by hand:

```scala
val queue = Rx.queue[Int]()

queue.subscribe(println)

queue.put(1)  // Prints: 1
queue.put(2)  // Prints: 2
queue.put(3)  // Prints: 3
```
