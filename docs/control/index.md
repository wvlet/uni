# Control flow

`wvlet.uni.control` retries failed calls, stops calls to a failing service, limits call rates,
closes resources, and runs blocking work in the background.

## Overview

| Component | Description |
|-----------|-------------|
| [Retry](./retry) | Retry a call with backoff or jitter |
| [Circuit Breaker](./circuit-breaker) | Stop calls to a failing service |
| [Rate Limiter](./rate-limiter) | Limit operations per second (JVM) |
| [Cache](./cache) | Cache an Rx value, or many values by key, with an optional expiry time |
| [Resource](./resource) | Close resources after use |
| [Background Task](./background-task) | Run a background worker that you can cancel and read progress from |
| [Fiber](./fiber) | Run plain blocking code concurrently with `join`, `parMap`, `race`, and scopes (JVM, Native) |

## Example

```scala
import wvlet.uni.control.{Retry, CircuitBreaker, Control}

// Retry a flaky operation
val result = Retry.withBackOff(maxRetry = 3).run {
  callExternalService()
}

// Protect with circuit breaker
val breaker = CircuitBreaker.withConsecutiveFailures(5)
val guarded = breaker.run {
  riskyOperation()
}

// Safe resource handling
Control.withResource(openConnection()) { conn =>
  useConnection(conn)
} // Automatically closed
```

## Package

```scala
import wvlet.uni.control.*
```
