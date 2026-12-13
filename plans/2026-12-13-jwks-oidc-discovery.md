# JWKS and OIDC discovery in wvlet.uni.auth

## Goals

- Let a server verify tokens from an identity provider given only the provider's issuer URL: discover its JWKS, fetch the signing keys, and follow key rotation without a restart.
- PR 2 of 4 for Wvlet's hosted access control. It builds on `JwtVerifier` and `JwtKey` from PR 1 (#1325). PR 3's `AuthFilter` calls the async verify added here.

## Background

- Providers publish `/.well-known/openid-configuration` (OIDC Discovery 1.0), which names a `jwks_uri`. The JWKS (RFC 7517) lists public keys by `kid`. Providers rotate keys by adding the new key first, then signing with it, then removing the old one.
- `JwtVerifier.verify` is synchronous with static keys. Fetching keys is network I/O, and Scala.js has no blocking HTTP, so the remote path must be async. uni's async HTTP client returns `Rx` on every platform.
- `GoogleOAuth.checkTokenUri` already enforces "HTTPS, or plain HTTP to loopback for tests" for token endpoints.
- `design/auth.md` (PR 1) requires keys to be built through the `JwtKey` constructors, so weak keys are refused whatever their source.

## Design

Lane: Standard. It touches a security boundary (which keys are trusted) and adds network fetches.

- **User flow:** `Oidc.verifier("https://idp.example.com").withAudience("my-api")` returns a `JwksVerifier` with the issuer set. Each request calls `verifier.verify(token)`, which returns an `Rx[Jwt]`. The first call discovers and fetches the keys; later calls use the cache. `Jwks.verifier(jwksUri)` does the same for a provider without discovery, and needs `withIssuer` like `JwtVerifier`. Failures are `JwtException`s: the token codes from PR 1, plus a new `KeyFetchFailed` when the provider can't be reached or answers badly.
- **A separate async type:** `JwksVerifier` is a separate type with only an async `verify`, so calling it synchronously doesn't compile. It has the same `withAudience` / `noAudienceCheck` / `withClockSkewSeconds` settings and runs the PR 1 checks unchanged once keys are found. `JwtVerifier` stays synchronous, with static keys.
- **Discovery URL:** a trailing `/` on the issuer is dropped before appending `/.well-known/openid-configuration`, and the document's `issuer` is compared with the issuer exactly as configured, so Auth0 (trailing `/`), Okta, and Google issuers all work. Entra needs its tenant-specific issuer (`https://login.microsoftonline.com/{tenant}/v2.0`): the multi-tenant `/common` document has a `{tenantid}` placeholder in `issuer`, so the exact match refuses it.
- **JWK parsing:** RSA (`n`, `e`) becomes RS256, and EC P-256 (`x`, `y`) becomes ES256, through the PR 1 constructors. Keys the verifier can't use are skipped, so one odd key doesn't break the set: `use: enc`, other curves or algorithms, symmetric `oct` keys, and keys too weak for the constructors. A key's own `alg`, when present, must match its type.
- **Cache:** keys are cached for the response's `Cache-Control: max-age`, clamped to between 1 minute and 24 hours, with 1 hour when absent. `no-store`/`no-cache` count as the minimum.
- **Rotation:** a token whose `kid` isn't in the cache triggers one refetch, at most once per `minRefreshInterval` (default 5 minutes), so a flood of tokens with random `kid`s can't turn the server into a fetch amplifier.
- **One fetch at a time:** the cache holds the in-flight fetch as a `Future` under a lock and hands each caller `Rx.future` of it, because `Rx` is cold and a shared `Rx` would fetch once per subscriber. A concurrency test checks that 20 parallel verifies make one request.
- **Fetch client:** no retries, 5 s connect and 10 s read timeouts, and no redirects, so an HTTPS `jwks_uri` can't redirect to plain HTTP and an unknown-`kid` refetch inside a request can't stall it for long.
- **Outages:** when a refresh fails, the last good keys stay in use, for at most 24 hours past their expiry; the next attempt waits `minRefreshInterval`. A cold start with no keys fails the request.
- **Discovery checks:** the document's `issuer` must equal the configured issuer exactly (OIDC Discovery 4.3). The issuer and `jwks_uri` must be HTTPS, except loopback for tests; an insecure configured URL is an `IllegalArgumentException` at build time, and an insecure discovered `jwks_uri` is `KeyFetchFailed`. The loopback test reuses `HttpServerSecurity`'s check, and `GoogleOAuth.checkTokenUri` keeps its own `CloudException`. Bodies over 1 MiB are refused after reading, with `Content-Length` checked first when present; the client has no streaming cap on every platform. The metadata keeps the authorization, token, device, and userinfo endpoints for PR 4.
- **Docs:** an "Identity providers" section on the Authentication page (Okta, Auth0, Google, Entra, and Keycloak issuer URL examples), plus the cache, rotation, and outage rules in `design/auth.md`.
- **Tests:** JWK parsing and `Cache-Control` parsing run on all platforms. An in-process fake IdP (`Http.server`) covers discovery, an issuer mismatch, a redirect to HTTP, key rotation, the refetch rate limit, expiry under an injected clock, stale keys during an outage, and one shared fetch for parallel verifies.

## Alternatives and Why Not?

- **A blocking `verify` that fetches on the JVM.** It would be different on Scala.js and would block server threads on a provider outage.
- **Refetching on every unknown `kid`.** It lets anyone trigger unlimited requests to the provider by sending tokens with made-up `kid`s.
- **Failing closed as soon as the cache expires.** A short provider outage would then log out every user, while the cached keys are still the provider's own.
