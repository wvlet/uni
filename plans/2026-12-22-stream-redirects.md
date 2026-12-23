# Follow redirects in sendStreaming and sendSSE

## Goals

- `sendStreaming` and `sendSSE` follow 301/302/303/307/308 with the rules `send` got in #1336, on the JVM, Node.js, and Scala Native.

## Background

- `DefaultHttpAsyncClient` follows redirects for `send` only. A streamed request with `onResponse` fails on a 3xx; one without it streams the body of the 3xx, which is usually empty.
- `sendStreaming(request)` streams error bodies too, and on the JVM without decompressing. Callers may depend on both.

## Design

Lane: Express — a known limitation with a clear diagnosis; pre-approved by the goal run.

- The client follows redirects, not the channels, so the limit, credential, method, and `Location` rules stay in one place.
- A channel ends a redirected stream with an `HttpException` that carries the response, as it does for a non-2xx status with `onResponse`. The client recovers from it by sending the next request.
- `onResponse`, `onConnect`, and telemetry see only the final response. Each hop is a resend event, and the async request filter runs for each hop.
- Still no retry: a stream that has started can't be replayed.
- The redirect suite covers both forms of `sendStreaming` and `sendSSE`, and now also runs on Scala Native.

## Alternatives and Why Not?

- **Always use the `onResponse` form inside the client.** Changes what `sendStreaming(request)` does with error bodies and compressed bodies.
