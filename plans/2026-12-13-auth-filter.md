# AuthFilter: bearer-token authentication for Uni HTTP servers

## Goals

- A Uni HTTP or RPC server can require an identity-provider token on every request with one filter, and router handlers read a typed identity instead of parsing headers.
- Works with the verifiers from PRs 1 and 2 (`JwtVerifier`, `JwksVerifier` from `Oidc.verifier`) and with a custom check, so hosted Wvlet servers can plug in Okta, Entra ID, or an internal token service.
- Wrong or missing tokens get a standard RFC 6750 answer that clients and browsers understand; an identity-provider outage does not look like a bad token.

## Background

- `RxHttpFilter` is the platform-neutral server filter (Netty, Node.js, Native). `RequestAttribute` already exists for this purpose: attributes never travel over the wire, so clients can't spoof them, and its Scaladoc sketches `object Auth: val Identity`.
- `JwtVerifier.verify` is synchronous; `JwksVerifier.verify` returns `Rx[Jwt]` and is deliberately a separate type (design/auth.md: a remote verifier can't be called in a blocking way). The filter must accept both without merging the types.
- `KeyFetchFailed` means the provider's keys could not be fetched. Answering 401 would make clients drop valid tokens and re-login during an outage.
- Server filters do not run on WebSocket connections (`HttpServerConfigBase` keeps them separate), and browsers can't set `Authorization` on a WebSocket handshake anyway.
- The router matches the raw path (`Route.splitPath`, no decoding), while `StaticFiles` decodes percent-encoded segments. A skip rule that decodes could treat `/%61ssets/data` as public while the router sends it to `/:tenant/data`; one that doesn't could pass `/assets/%2e%2e/...` to StaticFiles.
- RPC methods can't read the request today: `RPCDispatcher` binds arguments only from the JSON body. Router endpoints can take `Request`/`RequestAttributes` (`HttpRequestMapper`).

## Design

Lane: Standard — a new server-side security boundary (always-gate area).

User flow (a server author):
- Define an identity type and a key: `object Auth: val Identity = RequestAttribute[User]("identity")`.
- Build the filter from a verifier plus a mapping `Jwt => User`, add it to the server's filters after `CorsFilter`, and list public paths (UI assets, health check).
- Router handlers read `request.attribute(Auth.Identity)` or take `RequestAttributes`. RPC services are protected by the same filter (401 before dispatch), but reading the identity inside an RPC method needs argument binding that doesn't exist yet; that is a follow-up PR before PR 4 (user's choice). A client without a token gets 401 with `WWW-Authenticate: Bearer realm="..."`; an expired token gets `error="invalid_token"` and refreshes.
- To back out, remove the filter; nothing is stored.

Decisions:
- One filter type, generic in the identity: `AuthFilter[A]`, built from a `RequestAttribute[A]` and an authenticate function `String => Rx[A]`. Factory overloads adapt `JwtVerifier` (wrapped in `Rx`), `JwksVerifier`, and a plain `String => Rx[A]` for custom or opaque tokens; the JWT forms take the `Jwt => A` mapping. No shared supertype is added to the two verifiers.
- Token extraction: exactly one `Authorization` header with scheme `Bearer` (case-insensitive) and a token68 value. No `access_token` query parameter and no cookies (RFC 6750 discourages the former; cookies need CSRF rules and belong with the PR 4 browser flow).
- Answers:
  - No `Authorization`, or another scheme → 401, `WWW-Authenticate: Bearer realm="<realm>"` (no error code, per RFC 6750 3.1).
  - Malformed header or several `Authorization` headers → 400 with `error="invalid_request"`.
  - Any `JwtException` except `KeyFetchFailed`, or a `ServiceException` with `UNAUTHENTICATED` from a custom function → 401 with `error="invalid_token"`.
  - Body is a fixed short text. No `error_description`, token, claims, or exception message in the response; the reason (`JwtErrorCode`) is logged at debug level.
  - `KeyFetchFailed` → fails the request with a 503 `ServiceException` (`UNAVAILABLE_I2`) whose message is a fixed "Identity provider unavailable"; the `KeyFetchFailed` detail goes only in the cause, so the server logs it as a server error and the client never sees it.
  - Other exceptions (including a `ServiceException` the mapping throws, e.g. 403 for a user outside an allowed group) pass through unchanged.
- Realm defaults to the server-neutral `"api"`; `withRealm` changes it. Header values are quoted and validated.
- Paths:
  - `withPublicPaths(...)`: no authentication at all; the header is not read.
  - `withOptionalAuthPaths(...)`: a request without `Authorization` passes with no identity; a request with a bad token still gets 401, so a broken client is never silently anonymous.
  - Both match whole raw path segments (`/assets` matches `/assets` and `/assets/app.js`, not `/assets2`), with no decoding. A path containing `%`, an empty, `.` or `..` segment never matches, so it requires authentication. Public assets have plain names, so this costs nothing in practice.
- Lives in `wvlet.uni.auth`, next to the verifiers; it uses only shared HTTP types, so it runs on JVM, Scala.js, and Native.
- WebSocket endpoints are not covered; the docs say so (a token in the first message or a ticket is a later topic).
- Docs: a "Protect a server" section in docs/http/auth.md; design/auth.md gets the response and path rules (and design/README.md's auth line mentions them); `wvlet.uni.auth` joins docs/guide/for-ai-agents.md and the `uni` skill, with a plugin version bump.
- Tests: shared tests with an HS256 `JwtVerifier` and a custom function cover each answer, the path rules (including `%61ssets` and encoded `..`), and attribute propagation; JVM and Node.js tests run the filter over a real server with a fake IdP serving discovery and JWKS, including `KeyFetchFailed` → 503.

## Alternatives and Why Not?

- **A common `TokenVerifier` trait for `JwtVerifier` and `JwksVerifier`.** Would let a remote verifier be passed where a blocking one is expected, against design/auth.md; overloads give the same call site.
- **Fixed identity type (e.g. `Jwt` as the attribute).** Every handler would re-parse claims and the custom-function case (opaque tokens) could not produce a `Jwt`.
- **401 for `KeyFetchFailed`.** Clients would discard valid tokens and force re-login during a provider outage.
- **Include `error_description` with the failure code.** Helps debugging but tells an attacker which check failed; the server log has it.
- **Raw-prefix skip paths.** Simpler, but an encoded `..` could reach a protected route through a public prefix.
