# Name the host and port when an HTTP request can't connect

## Goals

- When the HTTP client can't reach a server, the error says which host and port it tried, on the JVM, Scala.js, and Scala Native.

## Background

- The JDK's client reports a refused connection and an unknown host as a `ConnectException` without a message. #1541 stopped the resulting `NullPointerException`, but the user still sees only `Reached max retry count 3/3: java.net.ConnectException`.
- Node's `fetch` reports `TypeError: fetch failed`, with the reason hidden in the JavaScript `cause`. Scala.js drops it.
- libcurl's messages name no target either.
- A URL can carry presigned signatures, API keys, and passwords, and these errors reach logs and responses.
- The retry classifier decides by exception type and cause, and reports the innermost exception it recognizes.

## Design

Lane: Express — a bug fix with a clear diagnosis, pre-approved in the auto-goal run of 2026-12-29.

- The message has the host and port only, never the path, query, or user info.
- **JVM**: still a `ConnectException`, or an `HttpConnectTimeoutException` when the connect timed out, with the JDK's exception as its cause. Retries stay the same.
- **Scala.js**: a request that `fetch` can't complete fails with an `HttpException` (`ConnectionFailed`), as the sync client on Node.js and Scala Native already do, with the JavaScript error as its cause. It includes the reason Node gives, such as `connect ECONNREFUSED`. An invalid request or a cancelled one keeps its own error.
- **Scala Native**: the same `HttpException` as today, with the target in the message.
- Tests cover `send`, `sendStreaming`, and `sendSSE` against a closed port, and that no path, query, or password shows up.

## Alternatives and Why Not?

- **Add the target in `HttpMaxRetryException`.** Streaming calls don't retry, so they would still not name it.
- **Put the origin or the URL in the message.** A URL can hold secrets.
