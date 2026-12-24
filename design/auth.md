# Authentication

Rules for `wvlet.uni.auth` that every change must keep. The user-facing page is [`docs/http/auth.md`](../docs/http/auth.md).

## Safe by default

- `JwtVerifier.verify` refuses to run while the issuer or audience check is on without an expected value. Turning a check off takes an explicit `noIssuerCheck()` / `noAudienceCheck()`; never make an empty value mean "any".
- `exp` is required. `nbf` and `iat` are checked when present. One clock-skew allowance covers all three.
- A `JwtKey` is bound to one algorithm, and only keys of the token's `alg` are tried. `none` is not a `JwtAlgorithm`, and `crit` is refused. Adding an algorithm means adding a key type for it, never a flag that lets an existing key verify a second algorithm.
- Key constructors reject weak keys (RSA under 2048 bits, HMAC secrets under 32 bytes, EC points off the curve). Key sources added later (JWKS) build keys through the same constructors.
- Claims are parsed only after the signature verifies. Duplicate JSON member names, and numeric dates outside 0 to year 9999, are refused.
- Base64url is decoded strictly (`Base64.decodeUrl`): no padding, no standard alphabet, canonical trailing bits.

## Remote keys

- `JwksVerifier.verify` is async (`Rx`) and a separate type from `JwtVerifier`, so a remote verifier can't be called in a blocking way. JWKs become keys only through the `JwtKey` constructors.
- Discovery accepts a document only when its `issuer` equals the configured issuer exactly (OIDC Discovery 4.3). Issuer, discovery, and `jwks_uri` URLs must be HTTPS or loopback HTTP. The fetch client follows no redirects (a redirect could downgrade to HTTP), does not retry, and stops reading a body at 1 MiB. `AuthHttp.send` streams the body to do that, and limits the whole call to the read timeout itself: a streamed response has no total timeout, and a fetch that hangs would block every later one. It fails a timed-out call on another thread than the shared timer's, which would otherwise run the callers waiting for a shared fetch or token refresh.
- "Loopback" means a host literal checked by `HttpServerSecurity.isLoopbackHost` (`localhost`, `127.x.y.z` or its `127.1` short form, IPv6 `::1`), never a DNS name such as `127.evil.example`. The server's default `Host` allowlist uses the same check; keep one helper.
- Only a failed fetch delays the next one (`minRefreshSeconds`, or 10 s on a cold start). Cache expiry and an unknown `kid` fetch at once, but an unknown `kid` within `minRefreshSeconds` of the last fetch doesn't, so random `kid`s can't amplify requests to the provider.
- One fetch at a time: the in-flight fetch is a `Future` shared under the lock (`Rx` is cold, so a shared `Rx` would fetch once per subscriber). Stale keys are used after a failed refresh for at most `maxStaleSeconds` past expiry; never extend that silently.

## Server filter

- `AuthFilter` answers per RFC 6750: no token (or another scheme) is a 401 with a bare `Bearer realm` challenge; a malformed header or several `Authorization` headers is a 400 `invalid_request`; a refused token is a 401 `invalid_token`. The body is the status text only: never the token, claims, `JwtException` message, or an `error_description`, which would tell a caller which check failed. Log the reason at debug level.
- `KeyFetchFailed` is a 503 `ServiceException` with a fixed message and the `JwtException` as its cause, never a 401: clients drop tokens on a 401, so a provider outage must not look like a bad token.
- Only failures of `authenticate` are mapped. A failure from the handler behind the filter passes through unchanged, even a `JwtException`.
- Public and optional-auth paths match whole segments of the raw path, because the router matches raw paths: decoding could let `/%61ssets/data` skip authentication and reach `/:tenant/data`. A path with `%`, `\`, a control character, an empty segment (except a trailing `/`), or a `.` or `..` segment never matches.
- On an optional-auth path a request without `Authorization` passes with no identity. A request that sends the header is authenticated, and another scheme is a 401, so a broken client is never silently anonymous.
- `JwtVerifier` and `JwksVerifier` stay separate types; `AuthFilter` takes each through its own overload.

## Identity in RPC

- A `RequestAttributes` parameter of an RPC method is server-provided (`MethodCodec.isServerProvided`): it has no weaver and no JSON field, and every place that derives RPC parameters skips it (`RPCClient` encoding, generated clients via `ServiceScanner`, MCP tool validation and schemas). A new place that lists RPC parameters must skip it too, or a caller could set it.
- RPC refuses a `Request` anywhere in a parameter type (`Option[Request]`, a case-class field). Binding one would hand the `Authorization` header to service code, and a JSON-decoded `Request` would be caller-built.
- A transport that builds its own `Request` before dispatch passes the outer request's attributes on (MCP over HTTP) or none (stdio, Electron IPC), never attributes taken from the message.

## Client login

- Public clients only: no client secret. The authorization code flow always uses PKCE S256 with a fresh 32-byte `state` and verifier from `SecureRandom`; there is no plain-challenge, implicit, or password flow.
- `completeAuthorization` checks `state` before anything else in the response, then the provider's `error`, then `iss` against the client's issuer when the response has one (RFC 9207). Parameters the client sets (`state`, `code_challenge`, `redirect_uri`, ...) can't be overridden through `params`.
- Token, authorization, and device endpoints, redirect URIs, and verification URIs must be HTTPS or loopback HTTP. Token requests go through `AuthHttp.send`: no redirects, no retries, and reading stops at 1 MiB whatever the status. Never send them with `sendStreaming(request, onResponse)`, which reads an error body without a limit; an error answer's body holds the `error` code, so it can't be refused unread. Only the `Bearer` token type is accepted.
- `OAuthException` carries the provider's `error` only when it is a plain code (`[A-Za-z0-9_.-]{1,64}`), never `error_description`.
- `TokenStore` runs one refresh at a time. Only `invalid_grant` clears the tokens (`login_required`); any other failure keeps them, so an outage doesn't log the user out. `save` and `clear` win over a refresh that finishes after them, and callers waiting on that refresh get their result. Before refreshing, and before clearing on `invalid_grant`, the store rereads its file, so CLI runs sharing it don't log each other out when the provider rotates refresh tokens.
- `bearerFilter` attaches the token only to its API's origin. The HTTP clients drop the headers in `HttpOrigin.credentialHeaders` when a redirect leaves the origin; access logs redact the same list. A new credential header that Uni sends goes into that list. In a browser, `fetch` follows redirects itself and drops `Authorization` (Chrome 119, Firefox 111, Safari 16.1); older browsers send it on, an accepted limit (`FetchChannel`). No browser drops the names in `HttpOrigin.apiKeyHeaders`, so a request that carries one follows no redirect there.
- The token file is restricted to 0600 before the tokens are written, then renamed into place. Browsers keep tokens in memory; only the pending request (with its verifier) goes to `sessionStorage`, and `complete` removes it before the exchange.

## No secrets in output

- `toString` of keys, verifiers, verified tokens, `OAuthTokens`, `AuthorizationRequest`, and `DeviceLogin` never shows a secret, the raw token, or a signature. `JwtException` messages never include the token, and header values they echo (`alg`, `kid`) are cut and JSON-quoted, so servers may log them or return them to clients.
- HMAC comparison runs in time that depends only on the lengths.

## Pure Scala

- The crypto (`Rsa`, `EcdsaP256`, `Sha256.hmac`) is shared code with no `java.security`, so JVM, Scala.js, and Scala Native verify identically. Verification uses only public values and needs no constant-time big-integer arithmetic; signing with a private key does (see `Rsa`'s blinding).
- Signing (`JwtSigner`) is `private[uni]`: uni's own OAuth assertions and tests use it.

## Tests

- RFC 7515 Appendix A vectors cover HS256, RS256, and ES256. Each `JwtErrorCode` has a negative test, including the RSA-key-as-HMAC-secret confusion.
- `AuthFilterTest` covers each `AuthFilter` answer and the path rules, including encoded and dot-segment paths; the fake-IdP suite runs the filter in a real server on the JVM and Node.js.
