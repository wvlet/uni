# CorsFilter: follow the server's withDetailedErrors

## Goals

- During development, a 500 that `CorsFilter` builds shows the exception message when the server has `withDetailedErrors(true)`, like every other 500 of that server.
- The default still hides the details.

## Background

- `CorsFilter` renders failures on allowed origins itself, so that the browser sees a 500 with CORS headers rather than a CORS error. It can't see the server's config, so it always hides details (PR #887).
- Every backend (Netty, built-in JVM, Native, Node.js) runs requests through `HttpServerConfigBase.effectiveHandler`.

## Design

- Lane: Express. A small fix with a clear diagnosis; the direction is pre-approved.
- `effectiveHandler` marks requests with an internal request attribute when the config enables detailed errors, and `CorsFilter` reads it. No backend needs its own code.
- It is also set when the server has no filters, because a router can carry `CorsFilter` itself.
- Without the attribute (default config, a WebSocket upgrade, or a request rebuilt by a filter), details stay hidden.
- Tests cover both settings, server and router filters, and a real Netty server.

## Alternatives and Why Not?

- `CorsFilter.withDetailedErrors`: a second switch that can disagree with the server's.
- Let the server add CORS headers to its own 500: the server would need to know the filter's policy.
