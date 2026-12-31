# Circuit breaker

`CircuitBreaker` stops calls to a service that keeps failing, so one failing service doesn't slow
down or break its callers.

## States

A circuit breaker is in one of three states:

- **Closed.** Calls run as usual.
- **Open.** Calls fail at once with `CircuitBreakerOpenException`.
- **Half-open.** One trial call runs to test whether the service has recovered. A success closes the circuit, and a failure opens it again. Until then, other calls fail as in the open state.

```
     ┌─────────┐
     │  Closed │ ◄── Normal operation
     └────┬────┘
          │ Failures exceed threshold
          ▼
     ┌─────────┐
     │   Open  │ ◄── Rejecting requests
     └────┬────┘
          │ Reset timeout expires
          ▼
     ┌──────────┐
     │Half-Open │ ◄── Testing recovery
     └────┬─────┘
          │
    Success│ Failure
          │     │
          ▼     ▼
       Closed  Open
```

## Create a circuit breaker

### Default

```scala
import wvlet.uni.control.CircuitBreaker

val cb = CircuitBreaker.default

val result = cb.run {
  externalServiceCall()
}
```

`run` records an exception from the block as a failure and rethrows it.

### Failure threshold

To open the circuit when too many recent calls fail, use `withFailureThreshold`:

```scala reset
// Open when 2 out of the last 5 calls fail. It stays closed for the first 4 calls
val cb = CircuitBreaker.withFailureThreshold(2, 5)

val result = cb.run {
  externalServiceCall()
}
```

### Consecutive failures

To open the circuit after a number of failures in a row, use `withConsecutiveFailures`:

```scala reset
// Open after 2 consecutive failures
val cb = CircuitBreaker.withConsecutiveFailures(2)

val result = cb.run {
  externalServiceCall()
}
```

### Always closed

To turn the circuit breaker off, for example in tests, use `alwaysClosed`:

```scala reset
val cb = CircuitBreaker.alwaysClosed
```

## Handle an open circuit

```scala reset
import wvlet.uni.control.{CircuitBreaker, CircuitBreakerOpenException}

val cb = CircuitBreaker.withFailureThreshold(1, 2)

try
  cb.run {
    externalService.call()
  }
catch
  case e: CircuitBreakerOpenException =>
    // Circuit is open, use fallback
    fallbackResponse()
```

## Read the state

```scala reset
val cb = CircuitBreaker.default

// Check state
cb.state match
  case CircuitBreaker.CLOSED =>
    println("Circuit is healthy")
  case CircuitBreaker.OPEN =>
    println("Circuit is open, requests blocked")
  case CircuitBreaker.HALF_OPEN =>
    println("Circuit is testing recovery")

// Check if connected
if cb.isConnected then
  println("Circuit breaker allows connections")
```

### Set the state

```scala reset
val cb = CircuitBreaker.default

// Manually open the circuit
cb.open()

// Set to half-open for probing
cb.halfOpen()

// Close the circuit
cb.close()
```

## Record results yourself

To use the circuit breaker without `run`, check the connection and record each result. Always record
one after `verifyConnection`: in the half-open state, other calls fail until the trial call reports
its result, or until the initial delay (30 seconds by default) has passed without one:

```scala reset
val cb = CircuitBreaker.default

// Verify connection before making request
cb.verifyConnection()

try
  val result = externalService.call()
  cb.recordSuccess()
  result
catch
  case e: Throwable =>
    cb.recordFailure(e)
    throw e
```

## Combine with retry

Put `cb.run` inside a [`Retry`](./retry):

```scala reset
import wvlet.uni.control.{CircuitBreaker, Retry}

val cb = CircuitBreaker.withFailureThreshold(5, 10)

val result = Retry.withBackOff(maxRetry = 3).run {
  cb.run {
    externalService.call()
  }
}
```
