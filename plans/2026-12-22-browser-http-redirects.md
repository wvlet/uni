# Follow redirects in browser HTTP clients

## Goals

- `Http.client.newAsyncClient` in a browser follows 301/302/303/307/308 wherever it can keep the limit and credential rules of #1336.
- Where a browser can't do the same, the client fails with a message that says so, and the docs say it too.

## Background

- `DefaultHttpAsyncClient` follows redirects hop by hop (#1332, #1336), so `FetchChannel` asks for `redirect: 'manual'`. Node.js then returns the real 3xx.
- A browser returns an opaque response instead: status 0, no `Location`. The client can't follow it, and callers see an `HttpException` with an empty message.
- The only way to follow a redirect in a browser is `redirect: 'follow'`. The page never learns the number of hops or their URLs.
- The Fetch standard already has the rules of #1336: the same method rewriting, and `Authorization` dropped when a redirect leaves the origin (since Chrome 119, Firefox 111, and Safari 16.1). Pages can't set `Cookie` or `Proxy-Authorization` at all.

## Design

Lane: Express — a known limitation with a clear diagnosis; pre-approved by the goal run.

- In a browser, `FetchChannel` lets `fetch` follow redirects only when no rule of #1336 can break: `maxRedirects` is at least 20, the browser's own limit, and the request has no `Authorization` header. Other runtimes keep hop-by-hop handling.
- Any other redirect in a browser throws a non-retryable `HttpException` that says why and, for the limit, how to allow it.
- Following by default, and following with `Authorization`, would weaken those rules. That is the user's decision, parked in the work item.
- Platform limits, documented in `docs/http/client.md`: the async request filter runs once, telemetry counts no redirects, and CORS applies to every hop.
- `sendStreaming` and `sendSSE` share the same `fetch` call, so they follow redirects in a browser too. The other platforms get this in the next PR.
- Tests run in headless Chromium against a local server: follow, method rewriting, streaming, and each refusal.

## Alternatives and Why Not?

- **Send with `manual` first and repeat with `follow` on an opaque redirect.** Sends a POST twice.
- **Follow by default and document the browser's limit of 20.** Silently exceeds the limit the caller set.
