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
- Discovery accepts a document only when its `issuer` equals the configured issuer exactly (OIDC Discovery 4.3). Issuer, discovery, and `jwks_uri` URLs must be HTTPS or loopback HTTP. The fetch client follows no redirects (a redirect could downgrade to HTTP), does not retry, and refuses bodies over 1 MiB.
- Only a failed fetch delays the next one (`minRefreshSeconds`, or 10 s on a cold start). Cache expiry and an unknown `kid` fetch at once, but an unknown `kid` within `minRefreshSeconds` of the last fetch doesn't, so random `kid`s can't amplify requests to the provider.
- One fetch at a time: the in-flight fetch is a `Future` shared under the lock (`Rx` is cold, so a shared `Rx` would fetch once per subscriber). Stale keys are used after a failed refresh for at most `maxStaleSeconds` past expiry; never extend that silently.

## No secrets in output

- `toString` of keys, verifiers, and verified tokens never shows a secret, the raw token, or a signature. `JwtException` messages never include the token, and header values they echo (`alg`, `kid`) are cut and JSON-quoted, so servers may log them or return them to clients.
- HMAC comparison runs in time that depends only on the lengths.

## Pure Scala

- The crypto (`Rsa`, `EcdsaP256`, `Sha256.hmac`) is shared code with no `java.security`, so JVM, Scala.js, and Scala Native verify identically. Verification uses only public values and needs no constant-time big-integer arithmetic; signing with a private key does (see `Rsa`'s blinding).
- Signing (`JwtSigner`) is `private[uni]`: uni's own OAuth assertions and tests use it.

## Tests

- RFC 7515 Appendix A vectors cover HS256, RS256, and ES256. Each `JwtErrorCode` has a negative test, including the RSA-key-as-HMAC-secret confusion.
