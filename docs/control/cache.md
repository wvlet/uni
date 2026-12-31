# Caching

The Rx `cache` operator keeps the last value of a stream. A later subscriber gets that value at
once, without waiting for the stream, which runs again and sends its new values.

## Cache a value

```scala
import wvlet.uni.rx.Rx
import java.util.concurrent.TimeUnit

// Keep the last result of an expensive operation
val cached = Rx.single(expensiveComputation())
  .cache

cached.subscribe(println)  // Computes and prints the value
cached.subscribe(println)  // Prints the cached value, then computes and prints a new one
```

To compute a value only once, see [Share one load](#share-one-load).

## Expire after a time

`expireAfterWrite` stops sending the cached value to new subscribers once it is older than the given
time. They then wait for the new value:

```scala
val expiring = Rx.single(fetchData())
  .cache
  .expireAfterWrite(5, TimeUnit.MINUTES)
```

## Read the cached value

`getCurrent` returns the last value without running the stream. It is `None` until a subscriber has
received a value, and it also returns a value that has expired:

```scala
cached.getCurrent match
  case Some(value) => println(s"Cached: ${value}")
  case None => println("No cached value")
```

## Refresh periodically

Combine `Rx.interval` with `cache`. Each subscriber runs its own interval, and `cache` gives a new
subscriber the last value without waiting for the first tick:

```scala
// Refresh data every 30 seconds
val refreshing = Rx
  .interval(30, TimeUnit.SECONDS)
  .flatMap(_ => Rx.single(fetchLatestData()))
  .cache

refreshing.subscribe { data =>
  updateUI(data)
}
```

## Share one load

To load a value once and share it with every caller, keep it in a `lazy val`:

```scala
class DataService:
  // Loaded when the first caller subscribes
  private lazy val data: Data = loadData()

  def getData: Rx[Data] = Rx.single(data)
```

## Fall back to the cached value

```scala
val robust = Rx.single(fetchFromPrimary())
  .recover {
    case _: NetworkException =>
      cachedFallback.getCurrent.getOrElse(defaultValue)
  }
```

For other operators, see [Rx operators](../rx/operators#cache).
