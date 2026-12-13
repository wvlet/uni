# JWT verification in wvlet.uni.auth

## Goals

- Let a uni server check a bearer token issued by an identity provider (Okta, Auth0, Google, Entra, Keycloak) and read its claims, on JVM, Scala.js, and Scala Native with the same code.
- First of four PRs for Wvlet's hosted access control: this JWT core, then `Jwks` + `OidcDiscovery`, then an `AuthFilter`, then client login flows. Each later PR builds on the key and verifier types defined here.

## Background

- uni already has the primitives in pure Scala: `Rsa.verifySha256` (RS256), `Sha256.hmac` (HS256), `java.util.Base64` and `BigInteger` (in every javalib), and the `JSON` parser. Scala Native has no `java.security`, which is why `Rsa` exists.
- `GoogleOAuth.jwtAssertion` signs an RS256 JWT by hand (string-built header and claims). It is the only JWT code in uni today.
- Common IdPs sign ID and access tokens with RS256; some deployments (Keycloak, Auth0, and Okta with custom keys) use ES256. HS256 covers shared-secret service tokens.
- The usual JWT verification bugs are `alg: none`, algorithm confusion (an RSA public key used as an HMAC secret), unchecked `aud`, and missing `exp`. The API must make these impossible by default, not opt-in.

## Design

Lane: Standard — a new public API on a security boundary (token verification).

- **Package `wvlet.uni.auth`.** JWT is not HTTP-specific, and the next PRs (`Jwks`, `OidcDiscovery`, `AuthFilter`) land in the same package. `Rsa` stays in `wvlet.uni.cloud`; the new code calls it.
- **User flow:** build a verifier once (keys, expected issuer and audience), call `verify(token)` per request, and get either verified claims or a `JwtException` with a code (malformed, unsupported algorithm, no matching key, bad signature, expired, not yet valid, wrong issuer, wrong audience). Messages never include the token.
- **Keys carry their algorithm.** A key is an RS256 RSA public key, an ES256 P-256 public key, or an HS256 secret. The header's `alg` must equal the selected key's algorithm, so `none` and algorithm confusion fail as "unsupported" or "no matching key". A `kid` in the header selects the key by id; without `kid`, keys of the header's algorithm are tried.
- **Safe defaults:** `exp` is required; the expected issuer and audience are required verifier inputs, and skipping either takes an explicit `noIssuerCheck()` / `noAudienceCheck()`; `aud` accepts a string or an array; `nbf` and `iat` are checked; one clock-skew allowance (default 60 s) applies to all time checks; the clock is injectable for tests. Tokens above a size cap are rejected before parsing. Base64url is strict: uni's `Base64` gains a URL-safe, unpadded variant that rejects `=`, `+`, and `/`.
- **Verified claims** give typed `issuer`, `subject`, `audience`, `expiresAt`, `issuedAt`, plus the parsed JSON for custom claims (`email`, `groups`, …). Claim mapping to a user identity stays in the caller (Wvlet).
- **ES256** is a new pure-Scala ECDSA P-256 verifier on `BigInteger` (JWS raw `r||s` signatures, range and on-curve checks). Verify only; ES256 signing was not requested.
- **Key strength** is checked when a key is built: RSA moduli under 2048 bits and HMAC secrets under 32 bytes (RFC 7518 3.2) are rejected. `Rsa.verifySha256` becomes a documented verification API with negative tests (wrong length, `s >= n`).
- **Signing** for RS256 and HS256 is `private[uni]` for now: `GoogleOAuth.jwtAssertion` moves onto it, and tests and the later fake IdP use it. It can go public when the client-flow PR needs it.
- **No secrets in `toString`:** HMAC secrets print as `****`; verified tokens print algorithm, `kid`, issuer, and subject, not the raw token or signature.
- **Docs:** a new "Authentication" page under HTTP & RPC (listed in the sidebar's module groups and `docs/modules.md`); JWKS and the filter join it in later PRs.
- **Contract:** a new `design/auth.md` holds the safe-default rules that PRs 2-4 must keep (required `aud`/`iss`, alg bound to key, no secrets in `toString` or errors).
- Tests use RFC 7515 Appendix A vectors (A.1 HS256, A.2 RS256, A.3 ES256) and RFC 7518 key formats, plus negative cases for each error code, run on all three platforms.

## Alternatives and Why Not?

- **A JWT library (jwt-scala, nimbus-jose-jwt).** Adds dependencies and does not run on Native; uni keeps minimal dependencies.
- **`java.security` on the JVM, pure Scala elsewhere.** Two code paths to keep identical in behavior; the pure path is already needed and fast enough for one verify per request.
- **Package `wvlet.uni.http.auth`.** JWTs are also used outside HTTP (signed assertions, offline tokens); the filter can still import from `wvlet.uni.auth`.
