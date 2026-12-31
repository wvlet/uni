# Retry

`Retry` runs a block again when it fails, with a wait between attempts. Use it for calls that fail
for a short time, such as network calls.

## Retry a call

```scala
import wvlet.uni.control.Retry

// Call up to 3 times with exponential backoff
val result = Retry.withBackOff(maxRetry = 3).run {
  callExternalService()
}
```

`maxRetry` counts every call, including the first one.

## Choose a wait strategy

### Exponential backoff

```scala reset
// Default exponential backoff
val result = Retry.withBackOff(maxRetry = 5).run {
  operation()
}

// With custom initial interval
val custom = Retry
  .withBackOff(initialIntervalMillis = 100)
  .withMaxRetry(5)
  .run {
    operation()
  }
```

### Jitter

`withJitter` picks a random wait between 0 and the backoff interval, so many clients don't retry at the same moment:

```scala reset
val result = Retry.withJitter(maxRetry = 3).run {
  operation()
}
```

### Bounded backoff

`withBoundedBackoff` limits the total wait time:

```scala reset
val retry = Retry.withBoundedBackoff(
  initialIntervalMillis = 1000,
  maxTotalWaitMillis = 50000
)

val result = retry.run {
  operation()
}
```

## Retry on specific errors

`retryOn` takes a partial function that returns a `ResultClass`. Other errors are thrown at once:

```scala reset
import wvlet.uni.control.{Retry, ResultClass}

val result = Retry
  .withBackOff(maxRetry = 3)
  .retryOn { case e: IllegalStateException =>
    warn(e.getMessage)
    ResultClass.retryableFailure(e)
  }
  .run {
    operation()
  }
```

## Classify errors

`withErrorClassifier` decides which errors to retry and how long to wait:

```scala reset
import wvlet.uni.control.{Retry, ResultClass}
import scala.concurrent.TimeoutException

val result = Retry
  .withBackOff(initialIntervalMillis = 10)
  .withMaxRetry(3)
  .withErrorClassifier {
    case e: TimeoutException =>
      ResultClass.retryableFailure(e).withExtraWaitMillis(100)
    case e =>
      ResultClass.nonRetryableFailure(e)
  }
  .run {
    operation()
  }
```

### Extra wait

A result class can make the next wait longer:

```scala
// Add fixed extra wait time
ResultClass.retryableFailure(e).withExtraWaitMillis(100)

// Add proportional extra wait time (20% of the wait, up to 5 seconds)
ResultClass.retryableFailure(e).withExtraWaitFactor(0.2)
```

## Turn off retry logging

```scala reset
val retry = Retry
  .withBackOff(initialIntervalMillis = 100)
  .withMaxRetry(10)
  .noRetryLogging  // Disable retry logging

val result = retry.run {
  operation()
}
```

## Run code before each retry

`beforeRetry` replaces the default log message. It runs after each failure that is retried, so not after the last one:

```scala reset
import wvlet.uni.control.Retry.RetryContext

val result = Retry
  .withBackOff(initialIntervalMillis = 0)
  .beforeRetry { (ctx: RetryContext) =>
    logger.info(s"Retry ${ctx.retryCount}, next wait: ${ctx.nextWaitMillis}ms")
  }
  .run {
    operation()
  }
```

## Pass a context to each attempt

`runWithContext` makes a value available as `ctx.context` in `beforeRetry`:

```scala reset
import wvlet.uni.control.Retry.RetryContext

val result = Retry
  .withBackOff(initialIntervalMillis = 0)
  .beforeRetry { (ctx: RetryContext) =>
    // ctx.context is Some("hello world")
  }
  .runWithContext("hello world") {
    operation()
  }
```

## Handle exhausted retries

After the last attempt fails, `run` throws `MaxRetryException`:

```scala reset
import wvlet.uni.control.Retry.MaxRetryException

try
  Retry.withBackOff(maxRetry = 3).run {
    failingOperation()
  }
catch
  case e: MaxRetryException =>
    logger.error(s"Failed after ${e.retryContext.retryCount} calls")
    logger.error(s"Last error: ${e.retryContext.lastError}")
    fallbackBehavior()
```

To stop calling a service that keeps failing, combine `Retry` with a [circuit breaker](./circuit-breaker).
