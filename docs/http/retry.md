# HTTP retry

The [HTTP client](./client) retries transient failures by default. This page covers what it retries, how to change the retry count, and how to add your own retry logic.

## Default retry behavior

The client sends a request up to 3 times: the first attempt and 2 retries, with exponential backoff
between them.

```scala
import wvlet.uni.http.{Http, HttpRequest}

val client  = Http.client.newSyncClient
val request = HttpRequest.get("https://api.example.com/users")

// Automatically retries on transient failures
val response = client.send(request)
```

## Configuring retries

```scala reset
// Send each request of this client up to 5 times, the first attempt included
val client = Http.client.withMaxRetry(5).newSyncClient

// Or derive a client with a different limit
val response = client.withMaxRetry(3).send(request)
```

## Disabling retry

```scala reset
// Disable for specific request
val response = client.noRetry.send(request)

// Or for the whole client
val noRetryClient = Http.client.noRetry.newSyncClient
```

## Retryable conditions

The HTTP client retries on:

| Condition | Description |
|-----------|-------------|
| Connection errors | `EOFException`, and on the JVM connection refused, closed channel, and protocol errors |
| Connect timeouts | On the JVM and Scala Native, for every request |
| Read timeouts | For GET, HEAD, PUT, and DELETE. The server may have handled the request, so POST and PATCH, and with them RPC calls, are not retried |
| 5xx server errors | All 5xx statuses. 503 adds an extra wait |
| 408, 410, 429, 499 | Request timeout, gone, rate limiting, client closed request |

## Non-retryable conditions

The client does not retry these conditions:

| Condition | Description |
|-----------|-------------|
| Other 4xx client errors | Such as 400, 401, 403, and 404 |
| SSL errors | Handshake, key, and peer verification failures (JVM) |
| `CircuitBreakerOpenException` | Circuit breaker is open |

The client throws a non-retryable status at once as an `HttpException`. It rethrows a
non-retryable exception, such as an SSL handshake failure, unchanged.

## Exception classification

```scala
import wvlet.uni.http.HttpExceptionClassifier

// Check if an exception is retryable
HttpExceptionClassifier.classifyExecutionFailure(exception).isRetryable match
  case true  => // Will be retried
  case false => // Will not be retried
```

## Backoff strategy

The default client uses exponential backoff without jitter:

1. Before the second attempt: 1s
2. Before the third attempt: 1.5s
3. Before a fourth attempt, with `withMaxRetry(4)` or more: ~2.3s
4. Each later wait grows 1.5x, up to 30s

## Handling max retry exceeded

`HttpMaxRetryException` is not an `HttpException`, so catch it separately:

```scala
import wvlet.uni.http.HttpMaxRetryException

try
  val response = client.send(request)
catch
  case e: HttpMaxRetryException =>
    println(s"Failed after ${e.retryContext.retryCount} attempts")
    println(s"Last error: ${e.getCause.getMessage}")
    // Use fallback or fail
```

## Custom retry logic

For your own retry rules, use [`Retry`](../control/retry) from `wvlet.uni.control`
around a `noRetry` client. A `noRetry` client reports each retryable failure,
such as a connection error, 429, or 5xx, as an `HttpMaxRetryException` whose
cause is the original error:

```scala reset
import java.io.IOException
import wvlet.uni.control.{ResultClass, Retry}
import wvlet.uni.http.HttpMaxRetryException

val response = Retry
  .withBackOff(maxRetry = 10, initialIntervalMillis = 500)
  .retryOn {
    case e: HttpMaxRetryException =>
      e.getCause match
        case _: IOException =>
          ResultClass.retryableFailure(e)
        case _ if e.statusCode == 429 =>
          ResultClass.retryableFailure(e)
        case _ =>
          ResultClass.nonRetryableFailure(e)
    case e =>
      ResultClass.nonRetryableFailure(e)
  }
  .run {
    client.noRetry.send(request)
  }
```

## Rate limiting

Wait longer before a retry after a 429:

```scala reset
import wvlet.uni.control.Retry
import wvlet.uni.http.HttpMaxRetryException

val response = Retry
  .withBackOff(maxRetry = 5)
  .beforeRetry { ctx =>
    ctx.lastError match
      case e: HttpMaxRetryException if e.statusCode == 429 && ctx.canContinue =>
        // Wait longer for rate limits
        Thread.sleep(ctx.retryCount * 1000L)
      case _ =>
        ()
  }
  .run {
    client.noRetry.send(request)
  }
```

## Combining with a circuit breaker

```scala reset
import wvlet.uni.control.CircuitBreaker

val breaker = CircuitBreaker.withConsecutiveFailures(5)

val response = breaker.run {
  client.send(request)  // Has built-in retry
}
```
