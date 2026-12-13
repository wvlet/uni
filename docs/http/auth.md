# Authentication

`wvlet.uni.auth` checks the bearer tokens that identity providers (Okta, Auth0, Google, Microsoft Entra ID, Keycloak) issue. It verifies a JWT's signature and claims, then gives you the claims to map to your own user identity. It is pure Scala, so the same code runs on the JVM, Scala.js, and Scala Native.

## Verify tokens from an identity provider

`Oidc.verifier` takes the provider's issuer URL. On the first verification it reads the provider's OpenID Connect discovery document (`/.well-known/openid-configuration`), then fetches the signing keys from its `jwks_uri`:

```scala
import wvlet.uni.auth.{JwksVerifier, Oidc}

val idp: JwksVerifier = Oidc
  .verifier("https://dev-123456.okta.com/oauth2/default")
  .withAudience("api://default")

// An Rx: it completes when the keys are fetched (or cached) and the token checks out
val user = idp.verify("eyJhbGciOiJSUzI1NiIsImtpZCI6...").map(jwt => jwt.subject)
```

`verify` returns an `Rx[Jwt]`, because fetching keys is network I/O. It works the same on the JVM, Scala.js, and Scala Native. It fails with a `JwtException`, with the codes listed in [Verify a JWT](#verify-a-jwt), plus `KeyFetchFailed` when the provider's keys can't be fetched.

The issuer must be exactly the `iss` value in the provider's tokens:

| Provider | Issuer |
|---|---|
| Okta | `https://{your-org}.okta.com/oauth2/default` (or another authorization server) |
| Auth0 | `https://{your-tenant}.auth0.com/` (with the trailing `/`) |
| Google | `https://accounts.google.com` |
| Microsoft Entra ID | `https://login.microsoftonline.com/{tenant-id}/v2.0` |
| Keycloak | `https://{host}/realms/{realm}` |

Entra ID needs the tenant-specific issuer: the multi-tenant `/common` discovery document has a `{tenantid}` placeholder as its issuer, which does not match any token.

How keys are fetched and cached:

- The discovery document's `issuer` must equal the configured issuer, and both URLs must use HTTPS. Plain HTTP is allowed only to `localhost` and other loopback addresses, for tests.
- Keys are cached for the JWK Set response's `Cache-Control: max-age`, clamped to between 1 minute and 24 hours. When the header is absent, the cache lasts 1 hour.
- A token whose `kid` is not cached causes one refetch, so a key rotation needs no restart. Such refetches happen at most once per 5 minutes (`withMinRefreshIntervalSeconds`), so tokens with made-up `kid`s can't flood the provider with requests.
- Concurrent verifications share one fetch.
- If a refresh fails, the last keys stay in use for up to 24 hours past their expiry.
- Fetches use short timeouts, no retries, and no redirects, and refuse responses over 1 MiB.

For a provider without discovery, give the JWK Set URL and the issuer:

```scala
import wvlet.uni.auth.Jwks

val keys = Jwks
  .verifier("https://idp.example.com/keys")
  .withIssuer("https://idp.example.com")
  .withAudience("my-api")
```

`Oidc.discover(issuer)` returns the provider's endpoints (`jwksUri`, `authorizationEndpoint`, `tokenEndpoint`, `deviceAuthorizationEndpoint`, `userinfoEndpoint`) as an `Rx[OidcProviderMetadata]`.

`Jwk.parseKeySet(json)` turns a JWK Set into `JwtKey`s, for keys you fetch or store yourself. It skips keys that can't be used to verify RS256 or ES256 signatures.

## Verify a JWT

With keys you already have, `JwtVerifier` checks tokens synchronously.

Build a `JwtVerifier` once with the signing keys, the expected issuer, and your audience (the client ID or API identifier registered with the provider). Then verify each token:

```scala
import wvlet.uni.auth.{Jwt, JwtException, JwtKey}
import wvlet.uni.log.LogSupport
import wvlet.uni.util.Base64
import java.math.BigInteger

object TokenCheck extends LogSupport:
  // The RSA public key from the provider's JWKS (`n` and `e`, Base64url)
  val key = JwtKey.rs256(
    modulus = BigInteger(
      1,
      Base64.decodeUrl(
        "ofgWCuLjybRlzo0tZWJjNiuSfb4p4fAkd_wWJcyQoTbji9k0l8W26mPddxHmfHQp-Vaw-4qPCJrcS2mJPMEzP1Pt0Bm4d4QlL-yRT-SFd2lZS-pCgNMsD1W_YpRPEwOWvG6b32690r2jZ47soMZo9wGzjb_7OMg0LOL-bSf63kpaSHSXndS5z5rexMdbBYUsLA9e-KXBdQOS-UTo7WTBEMa2R2CapHg665xsmtdVMTBQY4uDZlxvb3qCo5ZwKh9kG4LT6_I5IhlJH7aGhyxXFvUK-DWNmoudF8NAco9_h9iaGNj8q2ethFkMLs91kzk2PAcDTW9gb54h4FRWyuXpoQ"
      )
    ),
    publicExponent = BigInteger(1, Base64.decodeUrl("AQAB")),
    keyId = Some("key-1")
  )

  val verifier = Jwt
    .verifier
    .withKeys(key)
    .withIssuer("https://idp.example.com/")
    .withAudience("my-api")

  def userOf(token: String): Option[String] =
    try
      val jwt = verifier.verify(token)
      jwt.stringClaim("email").orElse(jwt.subject)
    catch
      case e: JwtException =>
        info(s"Rejected a token: ${e.getMessage}")
        None
```

`verify` returns a `Jwt` only after every check passes:

- The signature verifies with a key of the token's algorithm and `kid`.
- `exp` is present and not in the past.
- `nbf` and `iat`, when present, are not in the future.
- `iss` equals the expected issuer.
- `aud` (a string or an array) contains one of the expected audiences.

The time checks allow 60 seconds of clock difference; change it with `withClockSkewSeconds`. Otherwise `verify` throws a `JwtException`, whose `code` says which check failed: `Malformed`, `UnsupportedAlgorithm`, `NoMatchingKey`, `InvalidSignature`, `Expired`, `NotYetValid`, `InvalidIssuer`, `InvalidAudience`, or (for `JwksVerifier`) `KeyFetchFailed`. Its message never contains the token, so you can log it.

## Algorithms and keys

Each key is bound to one algorithm, and a token is checked only with keys of the algorithm in its `alg` header:

| Algorithm | Key | Used by |
|---|---|---|
| `RS256` | `JwtKey.rs256(modulus, publicExponent)`, at least 2048 bits | Most identity providers |
| `ES256` | `JwtKey.es256(x, y)`, a point on P-256 | Providers configured with EC keys |
| `HS256` | `JwtKey.hs256(secret)`, at least 32 bytes | Tokens signed with a shared secret |

Tokens with `alg: none`, any other algorithm, or a `crit` header are refused. Because keys are bound to algorithms, an RSA public key is never used as an HMAC secret.

When the token has a `kid` header, only keys with the same `keyId` (or with no `keyId`) are tried. Give each key the `kid` from the provider's JWKS so that a key rotation picks the right one, or let `Oidc.verifier` handle the keys.

## Issuer and audience

The issuer and audience checks are on by default. `verify` throws `IllegalStateException` until you set both or turn one off explicitly:

```scala
val internalVerifier = Jwt
  .verifier
  .withKeys(JwtKey.hs256("a shared secret of at least 32 bytes".getBytes("UTF-8")))
  // The secret is shared with one issuer only
  .noIssuerCheck()
  .withAudience("reports-service", "reports-batch")
```

Turn off the audience check (`noAudienceCheck()`) only when the keys sign tokens for your service alone. Keys of a public provider sign tokens for every application registered with it, and the audience is what tells yours apart.

## Reading claims

| Method | Claim |
|---|---|
| `issuer`, `subject` | `iss`, `sub` |
| `audience` | `aud`, as a list |
| `expiresAt`, `notBefore`, `issuedAt` | `exp`, `nbf`, `iat`, as `Instant` |
| `stringClaim(name)` | A string claim, e.g. `email` |
| `stringsClaim(name)` | A string or a string array, e.g. `groups` |
| `claim(name)` | Any claim, as a `JSONValue` |

`Jwt.toString` shows the algorithm, `kid`, issuer, and subject only, so logging a verified token does not print the token or other claims. Likewise, `JwtKey.hs256(...).toString` hides the secret.
