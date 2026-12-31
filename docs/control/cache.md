# Caching

The Rx `cache` operator keeps the last value of a stream. A later subscriber gets that value at
once, without waiting for the stream, which runs again and sends its new values. To keep many values
by key, with a size limit and an expiry time, see [Cache values by key](#cache-values-by-key).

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

## Cache values by key

`Cache` keeps values in memory by key. This one holds up to 1,000 users, and each for 10 minutes
after it was stored. When the cache is full, it drops the entry that was not used for the longest
time:

```scala
import wvlet.uni.control.cache.Cache
import java.util.concurrent.TimeUnit

val users = Cache
  .newBuilder
  .withMaximumSize(1000)
  .withExpirationAfterWrite(10, TimeUnit.MINUTES)
  .build((id: String) => loadUser(id))

users.get("u1")  // Some(user): loads the user at the first call
users.get("u1")  // Some(user): from the cache
users.invalidate("u1")
```

If the loading function throws, `get` throws the same exception and stores nothing. The cache is
thread-safe. It runs one load at a time, and other calls to the cache wait for it.

To store the values yourself, build a cache without a loading function:

```scala
val sessions = Cache
  .newBuilder
  .withExpirationAfterAccess(30, TimeUnit.MINUTES)
  .build[String, User]()

sessions.put("s1", user)
sessions.get("s1")  // Some(user)
sessions.get("s2")  // None
```

| Setting | Effect |
|---|---|
| `withMaximumSize(n)` | Keep at most `n` entries |
| `withMaximumWeight(w)` | Keep entries with a total weight of at most `w` (see below) |
| `withExpirationAfterWrite(time, unit)` | Drop an entry that was stored longer ago than this |
| `withExpirationAfterAccess(time, unit)` | Drop an entry that was not read or stored for this long |
| `withRefreshAfterWrite(time, unit)` | With a loading function, return the old value after this time and load a new one in the background |
| `withStats` | Count hits, misses, and loads, which `stats` returns |

Without a maximum size or weight, the cache has no limit.

When entries differ in size, limit their total weight instead of their number, and pass a function
that returns the weight of an entry:

```scala
// Up to 10 MB of images
val images = Cache
  .newBuilder
  .withMaximumWeight(10_000_000)
  .build[String, Array[Byte]]((name, bytes) => bytes.length)
```

A cache has either a maximum size or a maximum weight. An entry heavier than the maximum weight isn't
kept, and storing it also drops the other entries.

For other Rx operators, see [Rx operators](../rx/operators#cache).
