# Report a refused connection as such

## Goals

- A refused connection on the JVM reaches the caller as a connection error, not as a `NullPointerException`.

## Background

- The JDK's HTTP client throws `ConnectException` with a null message when a connection is refused.
- When retries are used up, `HttpMaxRetryException.fromCause` turns that message into a response text, and `HttpContent.text(null)` throws. This also hides the original exception.
- The sync and async clients share this code. Streaming calls aren't retried and raise the `ConnectException` itself.

## Design

- **Lane:** Express, a small fix with a clear diagnosis.
- An exception without a message is described by its `toString`, which is its class name. The retry exceptions, the retry warning, and the cut-stream error of the RPC client use this.
- Tests connect to a closed port through the sync, async, streaming, and server-sent event calls.

## Alternatives and Why Not?

- **Accept null in `HttpContent.text`:** callers would get an empty response and "max retry count 3/3: null", which still hides the reason.
