# Client login flows in wvlet.uni.auth

## Goals

- Let a uni client get a token from the identity provider that a uni server (`AuthFilter`, #1328) trusts, and send it on every call:
  - a CLI (e.g. `wvlet login`) logs in with the device authorization grant (RFC 8628);
  - a browser UI built with Scala.js logs in with the authorization code flow and PKCE (RFC 7636);
  - both keep the token fresh with the refresh token, so a user logs in once per session, not once per hour.
- This is PR 4 of the identity-provider chain (#1325 JWT, #1326 JWKS + discovery, #1328 `AuthFilter`, #1331 identity in RPC) and the last uni piece Wvlet needs for `wvlet login` and browser login.
- Out of scope: WebSocket authentication, confidential clients (client secrets), token introspection or revocation, server-side changes.

## Background

- `Oidc.discover(issuer)` already returns `authorizationEndpoint`, `tokenEndpoint`, and `deviceAuthorizationEndpoint`, and enforces HTTPS (loopback HTTP for tests), no redirects, no retry, and a 1 MiB body cap (`AuthHttp`).
- `HttpClientConfig.withRequestFilter` takes `HttpRequest => HttpRequest`: synchronous. A refresh is an HTTP call, and Scala.js can't block (`Rx.await` throws there), so a synchronous filter can't refresh a stale token in a browser.
- `GoogleCredentials` refreshes by blocking (JVM, Native, and Node.js through the worker-based sync channel), so it excludes browsers. `Rx.await` throws on all of Scala.js, so even the Node.js sync client can't wait for an `Rx`.
- The HTTP client follows redirects by default and copies every header, `Authorization` included, to the redirect target, whatever its host.
- CLIs and single-page apps are *public* OAuth clients: they can't keep a client secret, so PKCE and the device grant are the standard flows for them (RFC 8252, OAuth 2.0 for Browser-Based Apps BCP).

## Design

Lane: Standard — new public API in an always-gate area (credentials and OAuth), and an optional token file on disk.

User flow, CLI:
- `OAuthClient.discover(issuer, clientId)` (an `Rx`) reads the provider's endpoints.
- `client.deviceLogin(scopes)` returns the `user_code` and verification URL to print; `.tokens` polls the token endpoint until the user approves, then yields `OAuthTokens`.
- The CLI saves the tokens in `client.tokenStore.withFile(path)` and builds its HTTP or RPC client with the store's bearer filter for the API's origin. Expiry and refresh are then invisible.
- A later run builds the same store: it loads the saved tokens (the store knows the client's `tokenEndpoint` and `clientId`, so it can refresh) and skips the login when `store.hasTokens`. A refused refresh fails with a "login required" error, and the CLI runs the device login again.
- To log out, `store.clear()` deletes the saved tokens.

User flow, browser (Scala.js):
- `client.authorizationRequest(redirectUri, scopes)` creates `state` and a PKCE verifier; a small `.js` helper keeps them in `sessionStorage` and sends the page to the provider.
- On the redirect page the helper reads `code` / `state` / `error` from the URL, checks `state` (and `iss` when the provider sends it, RFC 9207), exchanges the code with the verifier, and removes the code from the address bar.
- The tokens go into an in-memory `TokenStore` used by the app's HTTP/RPC client.

Decisions:
- **Shared core, thin browser glue.** URL building, PKCE (S256 only, verifier from `SecureRandom`), token requests, device-flow polling, and error parsing are shared code, tested against the fake IdP on the JVM and Node.js; Native covers the parsing and PKCE logic. Only `window.location` / `sessionStorage` handling is `.js`.
- **Device polling follows RFC 8628:** waits `interval` (default 5 s), adds 5 s on `slow_down`, keeps going on `authorization_pending`, stops on `access_denied` / `expired_token` or when `expires_in` passes. Polling is an `Rx` timer, so it never blocks a thread or the browser.
- **Token store refreshes on demand:** `store.accessToken` returns the current token, refreshing with the `refresh_token` grant when it expires within 60 s. One refresh in flight at a time (shared, as in `RemoteKeySet`). A rotated refresh token replaces the old one.
  - A refused refresh (`invalid_grant`) clears the tokens and fails with a "login required" error; a network failure keeps them, so an outage doesn't log the user out.
- **Async request filter for the bearer token:** add `HttpClientConfig.withAsyncRequestFilter(HttpRequest => Rx[HttpRequest])`. It runs after the synchronous `requestFilter`, inside the retry loop, so each attempt and each redirect hop gets a fresh token. The async client runs it in its `Rx` chain; the sync client waits for it on the JVM and Native and refuses it on Node.js with a clear error (Node CLIs use the async client).
- **The token goes only to the API:** `store.bearerFilter(apiBaseUri)` attaches `Authorization: Bearer <token>` only to requests for that origin (scheme, host, port). Separately, the HTTP client drops `Authorization` (and `Cookie`) when a redirect leaves the original origin, as browsers and curl do, so no client leaks a credential on a redirect.
- **Token persistence:** in memory by default. `withFile(path)` (JVM, Native, Node.js) saves the tokens as JSON for CLIs: written to a temporary file in the same folder, set to owner-only (0600), then renamed, so the refresh token is never readable by others. On Windows, where POSIX permissions don't exist, the file relies on the user profile folder's ACLs. The browser keeps tokens in memory only: a refresh token in `localStorage` is readable by any injected script.
- **Same safety rules as the rest of `wvlet.uni.auth`:** token, issuer-derived endpoint, and redirect URIs must be HTTPS or loopback HTTP; no redirects or retries on token calls; `toString` of tokens, requests, and stores masks the access, refresh, and ID tokens and the PKCE verifier; error messages carry only the provider's `error` code.
- **ID token is passed through, not verified client-side:** it comes straight from the token endpoint over TLS (OIDC Core 3.1.3.7 allows this), and the server verifies the access token anyway. Apps that read identity from it can verify it with `Oidc.verifier(issuer).withAudience(clientId)`. No `nonce` is sent: PKCE already binds the code to this client (RFC 9700 2.1.1), and a nonce nobody checks protects nothing.
- Docs: a "Log in from a client" section in `docs/http/auth.md`; rules added to `design/auth.md`.
- Tests: the fake IdP gains authorize, token, and device endpoints; tests cover the PKCE exchange, each device-flow answer, refresh with rotation, refused refresh, the bearer filter in a real server round trip, no token on a cross-origin request or redirect, the token file's permissions, and masked `toString`.

## Alternatives and Why Not?

- **Only the synchronous `withRequestFilter`, refreshing in the background ahead of expiry.** A CLI idle past expiry would send an expired token and get a 401; browsers can't refresh inline at all.
- **Retry once on 401 after a forced refresh.** Useful later, but needs a response hook in the HTTP client; on-demand refresh covers normal expiry.
- **Implicit flow or ROPC (password grant).** Deprecated by OAuth 2.0 Security BCP (RFC 9700).
- **Keep browser tokens in `localStorage`.** Survives reloads, but exposes the refresh token to XSS; apps that want that can implement their own storage.
