# Rx Basics

Learn the fundamentals of reactive streams in Uni.

## Creating Streams

### Single Value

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

### From Sequence

```scala
val numbers = Rx.fromSeq(1 to 10)
val items = Rx.sequence("a", "b", "c")
```

### Empty Stream

```scala
val empty = Rx.empty[Int]
```

### From Try

```scala
import scala.util.{Success, Failure}

val fromSuccess = Rx.fromTry(Success(42))
val fromFailure = Rx.fromTry(Failure(Exception("error")))
```

### From Future

```scala
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global

val fromFuture = Rx.future(Future {
  Thread.sleep(100)
  "result"
})
```

## Reactive Variables

### Creating Variables

```scala
val counter = Rx.variable(0)
val name = Rx.variable("Alice")
```

### Updating Variables

```scala
counter := 5        // Set to 5
counter.update(_ + 1) // Increment
```

### Subscribing to Changes

```scala
counter.subscribe { value =>
  println(s"Counter is now: ${value}")
}

counter := 1  // Prints: Counter is now: 1
counter := 2  // Prints: Counter is now: 2
```

## Derived State

`Rx.computed` derives a value from variables and other computed values. Its inputs are listed, and
its function runs once per change however many subscribers there are:

```scala
val price    = Rx.variable(10)
val quantity = Rx.variable(1)
val total    = Rx.computed(price, quantity)(_ * _)

total.get // 10
total.subscribe(t => info(s"Total: ${t}"))
```

A subscriber receives a value when it differs from the last one, and never a mix of old and new
inputs. A computed holds no subscription of its own, so there is nothing to dispose of. Its function
only computes: writing state, or reading state that isn't listed, throws `RxStateException` to the
caller of `get` or to the code that wrote the input.

Equality (`==`) decides whether a value changed, so keep state immutable.

### State that changes together

Keep it in one variable. An update is one value, so subscribers see the fields change together:

```scala
case class Order(price: Int = 10, quantity: Int = 1)

val order = Rx.variable(Order())
val total = Rx.computed(order)(o => o.price * o.quantity)

order.update(_.copy(price = 20, quantity = 3)) // total emits 60 once
```

Inputs are read together, so `Rx.computed` also combines values derived from the same variable.
Subscribers are called in the order they subscribed, so an outer DOM section updates before the
sections inside it.

Use `computed` for state, which always has a current value, and `join` to combine event streams.

## Subscribing to Streams

### Basic Subscription

```scala
val cancelable = Rx.fromSeq(1 to 5).subscribe { value =>
  println(value)
}
```

### Canceling Subscriptions

```scala
val cancelable = stream.subscribe(println)

// Later...
cancelable.cancel
```

### Running to Completion

```scala
// Run and handle each value
stream.run { value =>
  processValue(value)
}
```

### Awaiting Result (JVM only)

```scala
val result = Rx.single(computeValue()).await
```

## Stream Events

A stream emits values as `OnNext`, reports errors it continues past as `OnError`, and ends at most
once, with `OnCompletion` or `OnFailure`. See [Stream Events](./events) for the rules, event traces
of common streams, and what each way of running a stream delivers.

## Timers and Intervals

### One-time Delay

```scala
import java.util.concurrent.TimeUnit

// Emit after 1 second
val delayed = Rx.timer(1, TimeUnit.SECONDS)
delayed.subscribe(_ => println("Timer fired!"))
```

### Periodic Interval

```scala
// Emit every 500ms: each tick is the milliseconds since the previous one
val ticker = Rx.interval(500, TimeUnit.MILLISECONDS)
  .take(10)  // Limit to 10 emissions
  .subscribe(ms => println(s"Tick after ${ms} ms"))
```

Each new value pushed into a variable that feeds `flatMap` cancels the inner
stream still running, so only the newest request answers:

<UiGallery story="rx-async/switch" embed height="460px" />

## Option Streams

### Creating RxOption

```scala
val maybeValue = Rx.option(Some(42))
val noValue = Rx.none
```

### Converting to RxOption

```scala
val optionStream = Rx.variable[Option[Int]](None).toOption
```

## Queues

Push values manually:

```scala
val queue = Rx.queue[Int]()

queue.subscribe(println)

queue.put(1)  // Prints: 1
queue.put(2)  // Prints: 2
queue.put(3)  // Prints: 3
```

## Best Practices

1. **Cancel subscriptions** when no longer needed
2. **Use variables** for mutable state
3. **Prefer lazy evaluation** with `Rx.single`
4. **Handle errors** with `recover`
5. **Limit infinite streams** with `take`
