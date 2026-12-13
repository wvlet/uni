# Caching

The Rx `cache` operator keeps the last value of a stream, so later subscribers reuse it instead of
running the computation again.

## Cache a value

```scala
import wvlet.uni.rx.Rx
import java.util.concurrent.TimeUnit

// Cache the result of an expensive operation
val cached = Rx.single(expensiveComputation())
  .cache

// Multiple subscriptions reuse the cached value
cached.subscribe(println)  // Computes
cached.subscribe(println)  // Uses cached
```

## Expire after a time

`expireAfterWrite` recomputes the value once it is older than the given time:

```scala
val cached = Rx.single(fetchData())
  .cache
  .expireAfterWrite(5, TimeUnit.MINUTES)

// Value is recomputed after 5 minutes
```

## Read the cached value

```scala
val cached = Rx.single(fetchData()).cache

// Check current cached value
cached.getCurrent match
  case Some(value) => println(s"Cached: ${value}")
  case None => println("No cached value")
```

## Refresh periodically

Combine `Rx.interval` with `cache`:

```scala
import java.util.concurrent.TimeUnit

// Refresh data every 30 seconds
val refreshing = Rx
  .interval(30, TimeUnit.SECONDS)
  .flatMap(_ => Rx.single(fetchLatestData()))
  .cache

// Subscribers always get the latest cached value
refreshing.subscribe { data =>
  updateUI(data)
}
```

## Share one load

Return the same cached `Rx` from a service, so callers share one load:

```scala
class DataService:
  private val cache = Rx.single(loadData()).cache

  def getData: Rx[Data] = cache
```

## Fall back to the cached value

```scala
val robust = Rx.single(fetchFromPrimary())
  .recover {
    case _: NetworkException =>
      cachedFallback.getCurrent.getOrElse(defaultValue)
  }
  .cache
```

For other operators, see [Rx operators](../rx/operators#cache).
