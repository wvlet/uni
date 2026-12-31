# Rate limiter

`RateLimiter` caps how many operations run per second, for example 100 calls per second to an
external API. To cap how many operations run at the same time, use a semaphore instead.

`RateLimiter` is in `wvlet.uni.control` and runs on the JVM only.

```scala
import wvlet.uni.control.RateLimiter
```

## Choose an algorithm

| Algorithm      | Bursts          | Best For                                              |
|----------------|-----------------|-------------------------------------------------------|
| Token bucket   | Allowed         | Steady average rate with occasional bursts (default)  |
| Fixed window   | At boundaries   | Quotas per window, such as 100 requests per minute    |
| Sliding window | Up to the limit | A strict limit over any rolling window                |

Start with the token bucket unless you need a fixed quota per window.

## Token bucket

Tokens refill at a steady rate, up to a capacity of `burstSize`. Each operation takes one or more
tokens. The limiter allows a burst up to `burstSize` and then holds the steady rate: `acquire` returns
once its own tokens are there, so after a burst each call waits.

```scala
val limiter = RateLimiter
  .newBuilder
  .withPermitsPerSecond(100.0)
  .withBurstSize(20)
  .build()

// Blocks until a token is available; returns the wait time in ms
val waitedMs = limiter.acquire()

// Non-blocking variant
if limiter.tryAcquire() then
  callExternalService()
```

### Run a block under the limit

```scala
val result = limiter.withLimit {
  callExternalService()
}
```

### Acquire several permits

Use this when operations have different costs, such as a bulk API call:

```scala
limiter.acquireN(5)
limiter.withLimitN(10) {
  bulkUpload(batch)
}
```

### Builder options

```scala reset
import wvlet.uni.control.{RateLimiter, Ticker}

val limiter = RateLimiter
  .newBuilder
  .withPermitsPerSecond(50.0)      // steady rate
  .withBurstSize(10)               // max tokens stored
  .withTicker(Ticker.systemTicker) // injectable for tests
  .build()
```

### Steady output

With `burstSize = 1`, the token bucket allows no burst and runs operations at a constant rate, like
a leaky bucket:

```scala
val smooth = RateLimiter.newBuilder
  .withPermitsPerSecond(10.0)
  .withBurstSize(1)
  .build()
```

Above about 1,000 operations per second, a thread sleeps longer than the short wait it asks for, so
a burst size of 1 falls behind the rate. To hold a high rate, allow a burst of about 10
milliseconds, such as `withBurstSize(50)` for 5,000 operations per second.

## Fixed window

The fixed window allows up to `maxOperations` in each window. The counter resets at each window
boundary, so traffic can spike around a boundary.

```scala reset
import java.util.concurrent.TimeUnit

val limiter = RateLimiter.fixedWindow(
  maxOperations = 100,
  windowDuration = 1,
  unit = TimeUnit.MINUTES
)
```

## Sliding window

The sliding window allows up to `maxOperations` in any rolling `windowDuration`. It keeps a
timestamp for each request.

```scala reset
import java.util.concurrent.TimeUnit

val limiter = RateLimiter.slidingWindow(
  maxOperations = 100,
  windowDuration = 1,
  unit = TimeUnit.MINUTES
)
```

## Unlimited

`RateLimiter.unlimited` never waits. Use it as a default or in tests:

```scala reset
val limiter = RateLimiter.unlimited
```

## Inspect the state

Every algorithm has these methods:

```scala
limiter.ratePerSecond          // configured rate
limiter.availablePermits       // current permits available
limiter.estimatedWaitTimeMillis // projected wait for the next permit
```

## Test with a manual ticker

Pass `Ticker.manualTicker` to move time by hand. The ticker controls token refill, not blocking, so
test the limiter with `tryAcquire` and `availablePermits`:

```scala reset
import wvlet.uni.control.{RateLimiter, Ticker}

val ticker  = Ticker.manualTicker
val limiter = RateLimiter
  .newBuilder
  .withPermitsPerSecond(1.0)
  .withBurstSize(1)
  .withTicker(ticker)
  .build()

limiter.tryAcquire() shouldBe true
limiter.tryAcquire() shouldBe false

ticker.advance(1_000_000_000L) // advance 1 second
limiter.tryAcquire() shouldBe true
```

`acquire`, `acquireN`, and `withLimit` wait on the wall clock, even with a manual ticker. Test them
with the system ticker and short intervals.

## Combine with retry and a circuit breaker

To call a rate-limited external API, wrap the limiter in a [`CircuitBreaker`](./circuit-breaker)
and a [`Retry`](./retry):

```scala reset
import wvlet.uni.control.{CircuitBreaker, RateLimiter, Retry}

val limiter = RateLimiter.newBuilder.withPermitsPerSecond(10.0).build()
val breaker = CircuitBreaker.withConsecutiveFailures(5)

val result = Retry.withBackOff(maxRetry = 3).run {
  breaker.run {
    limiter.withLimit {
      callExternalService()
    }
  }
}
```
