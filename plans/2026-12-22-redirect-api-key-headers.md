# Keep API keys off cross-origin redirects

## Goals

- `x-api-key`, `x-goog-api-key`, and `x-amz-security-token` never follow a redirect to another origin, on any platform.
- Access logs redact the same headers.

## Background

- When a redirect leaves the origin, the clients drop `Authorization`, `Cookie`, and `Proxy-Authorization` (#1336, and #1383 for streams). Other headers are sent on.
- Uni's LLM and AWS clients send three more credential headers: `x-api-key` (Anthropic), `x-goog-api-key` (Gemini), and `x-amz-security-token` (AWS SigV4). An access log redacts only the first.
- In a browser, `fetch` follows redirects itself (#1390) and drops only the headers it knows, such as `Authorization`. The page can't see the redirect or remove a header.

## Design

Lane: Standard — it changes a security boundary. The user approved this direction, with auto-merge, on 2026-12-22 ("Drop all three").

- One list of credential headers serves both redirects and the default redaction of access logs, so the two can't drift apart. Logs also redact `Set-Cookie`, as today.
- JVM, Node.js, and Scala Native drop all of them when a redirect leaves the origin, for `send`, `sendStreaming`, and `sendSSE`. A redirect within the origin keeps them.
- In a browser, a request that carries one of the three new headers follows no redirect, not even within the origin, because the page can't tell the two apart. The call fails with an `HttpException` that names the header.
- Requests without these headers behave as before.
- There is no client setting for more names; the user left it out.
- `Mcp-Session-Id`, which the MCP client sends, is not covered. It is parked as a separate decision.
- An async request filter still runs for every hop, after the headers are dropped, so a filter that adds a key must check the origin, as `bearerFilter` does. The docs say so.
- `docs/http/client.md`, `docs/http/server.md`, and `design/auth.md` get the new rules.
- Tests use real cross-origin redirects on each platform, and headless Chromium for the browser rule.

## Alternatives and Why Not?

- **Turn redirects off in the LLM clients.** Leaves callers who set these headers themselves exposed.
- **Follow in browsers and accept the leak.** Unlike `Authorization`, no browser version drops these headers.
