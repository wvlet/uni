# Make uni's HTTP clients follow redirects

## Goals

- `send` on `Http.client` (sync and async) follows 301/302/303/307/308 to the `Location`, as `HttpClientConfig.followRedirects = true` (the default) already promises.
- With `noFollowRedirects`, the caller gets the 3xx response back instead of an `HttpException("Found")`.
- A redirect to another origin never carries `Authorization`, `Cookie`, or `Proxy-Authorization`, checked end to end.

## Background

- The channels never follow on their own (JVM `Redirect.NEVER`, Fetch/Node `redirect: 'manual'`, curl `FOLLOWLOCATION = 0`), so `DefaultHttpClient` owns redirects.
- But the retry loop classifies every response first, and `HttpExceptionClassifier.classifyHttpResponse` turns any 3xx except 304 into a non-retryable `HttpException`. The `isFollowableRedirect` branch after it is unreachable, so no client has ever followed a redirect.
- Today every non-2xx except 304 is thrown. Callers that use `noFollowRedirects` (`AuthHttp.client` for JWKS and OIDC discovery, cloud credential clients) already check `isSuccessful`, so a returned 3xx ends in the same failure they report today.
- The RPC client decodes the body without checking the status, so a returned 3xx would decode as an empty or wrong body.
- `HttpOrigin.redirectRequest` (#1332) strips credential headers on a cross-origin redirect, but `withUri(location)` passes a relative `Location` (`/next`, `next`) through as is, so it would be sent without a host.

## Design

Lane: Standard — changes what every `Http.client` caller sees for a 3xx response.

- Classify the five followable redirects as completed results (not retried, not thrown). The client follows them when `followRedirects` is on and returns them otherwise. They join 304 as the only non-2xx statuses returned instead of thrown; 300 and 305 still throw.
- The RPC client throws `HttpException.fromResponse` for any non-2xx response it gets back, so an unfollowed redirect fails as an HTTP error, not a decode error.
- Resolve `Location` against the current request URI per RFC 3986 with a small shared helper (`java.net.URI.resolve` follows RFC 2396 and turns `x` on `http://h` into `http://hx`). Same-origin checks use the resolved URI.
- Keep today's rules for method rewriting (POST → GET on 301/302/303), `maxRedirects`, and a missing `Location` (error).
- Tests on JVM and Node.js, both clients: follow a 302 and a 307, relative locations, `noFollowRedirects` returns the 3xx, too many redirects, RPC on an unfollowed redirect, and a localhost → 127.0.0.1 redirect where the server sees no credential, both from static headers and from `bearerFilter`. Native's curl channel runs the same client code; run its HTTP tests too.
- Known limits, unchanged by this PR:
  - `sendStreaming` and `sendSSE` don't follow redirects; they fail on a 3xx as on any non-2xx.
  - In a browser, `fetch` with `redirect: 'manual'` returns an opaque status-0 response, so browser clients neither follow nor return the 3xx. Node.js is unaffected.

## Alternatives and Why Not?

- **Return every 3xx as a response.** Wider than the bug; 300 and 305 have no client behaviour to hand them to.
- **Let the channels follow redirects natively.** Loses `maxRedirects`, the credential stripping, and the same behaviour on every platform.
