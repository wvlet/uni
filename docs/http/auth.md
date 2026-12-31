# Authentication

`wvlet.uni.auth` checks the bearer tokens that identity providers (Okta, Auth0, Google, Microsoft Entra ID, Keycloak) issue. It verifies a JWT's signature and claims, then gives you the claims to map to your own user identity. `AuthFilter` does this for every request to a Uni HTTP server. It is pure Scala, so the same code runs on the JVM, Scala.js, and Scala Native.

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

Entra ID needs the tenant-specific issuer. The multi-tenant `/common` discovery document has a `{tenantid}` placeholder as its issuer, and that placeholder matches no token.

The verifier fetches and caches keys as follows:

- The discovery document's `issuer` must equal the configured issuer, and both URLs must use HTTPS. Plain HTTP is allowed only to `localhost` and other loopback addresses, for tests.
- Keys are cached for the JWK Set response's `Cache-Control: max-age`, clamped to between 1 minute and 24 hours. When the header is absent, the cache lasts 1 hour.
- A token whose `kid` is not cached causes one refetch, so a key rotation needs no restart. These refetches happen at most once per 5 minutes (`withMinRefreshIntervalSeconds`).
- If a refresh fails, the last keys stay in use for up to 24 hours past their expiry.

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

## Protect a server

`AuthFilter` is a server filter that requires `Authorization: Bearer <token>` on each request. It verifies the token, maps it to your own identity type, and gives the identity to handlers as a request attribute:

```scala
import wvlet.uni.auth.{AuthFilter, Oidc}
import wvlet.uni.http.{Http, Request, RequestAttribute, Response}

case class User(id: String, email: Option[String])

object Auth:
  val Identity: RequestAttribute[User] = RequestAttribute("identity")

val auth = AuthFilter(
  Auth.Identity,
  Oidc.verifier("https://dev-123456.okta.com/oauth2/default").withAudience("api://default")
) { jwt =>
  User(jwt.subject.getOrElse(""), jwt.stringClaim("email"))
}.withPublicPaths("/", "/assets", "/health")

Http
  .server
  .withPort(8080)
  .withFilter(auth)
  .withHandler { (request: Request) =>
    val user = request.attribute(Auth.Identity)
    Response.ok.withTextContent(s"Hello ${user.map(_.id).getOrElse("guest")}")
  }
  .start()
```

A REST controller method can take `RequestAttributes` and read the identity from it. So can an RPC method, as the next section shows.

### Identity in RPC methods

An RPC method reads the identity from a `RequestAttributes` parameter. The server fills this parameter from the request that `AuthFilter` checked, so a caller can't set it:

```scala
import wvlet.uni.http.{RequestAttributes, ServiceStatus}
import wvlet.uni.http.rpc.RPCRouter

trait ProjectApi:
  def listProjects(attrs: RequestAttributes): Seq[String]

class ProjectApiImpl extends ProjectApi:
  def listProjects(attrs: RequestAttributes): Seq[String] =
    val user = attrs
      .get(Auth.Identity)
      .getOrElse(throw ServiceStatus.UNAUTHENTICATED_U13.newException("Login required"))
    Seq(s"${user.id}/default")

Http
  .server
  .withPort(8080)
  .withFilter(auth)
  .withRPCHandler(RPCRouter.of[ProjectApi](ProjectApiImpl()))
  .start()
```

- Clients leave the parameter out: `rpc.call[Seq[String]]("listProjects")`. Generated clients and MCP tool schemas don't show it.
- A field with the same name in the JSON body is ignored.
- A request without an identity, e.g. on an optional-auth path, gets attributes without `Auth.Identity`. The method decides what that means.
- `MCPServer.httpHandler` passes the HTTP request's attributes to its tools, so MCP tools behind `AuthFilter` read the identity the same way. Over stdio, the attributes are empty.

`AuthFilter` accepts three kinds of verifier:

- A `JwksVerifier` from `Oidc.verifier` or `Jwks.verifier`, as above.
- A `JwtVerifier` with keys you already have: `AuthFilter(Auth.Identity, Jwt.verifier.withKeys(key)...)(jwt => ...)`.
- A function `String => Rx[A]`, for tokens that are not JWTs: `AuthFilter(Auth.Identity, token => lookUp(token))`. Fail with `ServiceStatus.UNAUTHENTICATED_U13.newException(...)` to refuse a token.

How the filter answers, following RFC 6750:

| Request | Answer |
|---|---|
| No `Authorization` header, or a scheme other than `Bearer` | 401, `WWW-Authenticate: Bearer realm="api"` |
| A `Bearer` value that is not a token, or several `Authorization` headers | 400, `WWW-Authenticate: Bearer realm="api", error="invalid_request"` |
| A token that fails verification, such as an expired token or a bad signature | 401, `WWW-Authenticate: Bearer realm="api", error="invalid_token"` |
| The provider's keys can't be fetched (`KeyFetchFailed`) | 503 `Identity provider unavailable` |
| A valid token | The handler runs with the identity set |

The body of a 400 or 401 is only the status text. The filter's own answers never contain the token, its claims, or the details of a failed verification. The filter logs the details at debug level. A provider outage is a 503, not a 401, so clients keep their tokens and retry. An exception that the identity mapping throws, such as a `ServiceException` with `PERMISSION_DENIED_U14` for a user outside an allowed group, passes through and becomes its own response. The client sees its message, so leave claims out of it. Change the realm with `withRealm`.

### Public paths

- `withPublicPaths(paths*)` serves these paths without reading `Authorization`, for example the UI's assets and a health check.
- `withOptionalAuthPaths(paths*)` lets requests without an `Authorization` header through, with no identity attribute. The filter still verifies a request that sends one. A bad token, or a scheme other than `Bearer`, gets 401.

Each path matches itself and the paths below it. For example, `/assets` matches `/assets/app.js` but not `/assets2`. `/` matches only the root. A request path containing `%`, `\`, a control character, a `.` or `..` segment, or an empty segment (other than a trailing `/`) never matches, so such a request needs a token.

Add `AuthFilter` after `CorsFilter`, so browsers' CORS preflights, which carry no token, are answered first. Server filters don't run on WebSocket connections, so `AuthFilter` doesn't protect WebSocket routes.

## Log in from a client

`OAuthClient` gets tokens for a user from the provider, as a public client (no client secret). `TokenStore` keeps them fresh with the refresh token, and its `bearerFilter` attaches the access token to your HTTP or RPC client:

```scala
import wvlet.uni.auth.OAuthClient
import wvlet.uni.http.Http
import wvlet.uni.log.LogSupport

object Login extends LogSupport:
  val api = "https://api.example.com"

  // A CLI: the device authorization grant (RFC 8628)
  val tokens = OAuthClient
    .discover("https://dev-123456.okta.com/oauth2/default", clientId = "my-cli")
    .flatMap { client =>
      val store = client.tokenStore.withFile(s"${sys.props("user.home")}/.my-cli/tokens.json")
      client
        .deviceLogin(Seq("openid", "offline_access"))
        .flatMap { login =>
          info(s"Open ${login.verificationUri} and enter ${login.userCode}")
          login.tokens
        }
        .map { tokens =>
          store.save(tokens)
          Http.client.withAsyncRequestFilter(store.bearerFilter(api)).newAsyncClient
        }
    }
```

- `deviceLogin` returns the code to show the user; `tokens` polls the provider until the user approves, as RFC 8628 describes (`authorization_pending`, `slow_down`). It fails with `access_denied` or `expired_token` when the user declines or waits too long.
- `withFile` saves the tokens for later runs, readable only by the owner (0600). A later run builds the same store and skips the login while `store.hasTokens`. Ask for `offline_access` (or your provider's equivalent) to get a refresh token.
- `bearerFilter(api)` refreshes the access token when it expires within 60 seconds, and attaches it only to requests for the origin of `api`. When the provider refuses the refresh token, the store clears the tokens and fails with `login_required`: run the login again. A network failure keeps the tokens.
- `store.clear()` logs out on this device.

In a browser (Scala.js), `BrowserLogin` runs the authorization code flow with PKCE:

```scala skip
import wvlet.uni.auth.BrowserLogin

// Each call of tokenStore makes a new store, so keep this one
val store = client.tokenStore

// On the login button: keeps the PKCE verifier in sessionStorage and leaves for the provider
BrowserLogin.start(client, redirectUri = "https://app.example.com/callback")

// On the page at redirectUri
if BrowserLogin.isCallback then
  BrowserLogin.complete(client).map(tokens => store.save(tokens))
```

`complete` checks `state` (and `iss` when the provider sends it, RFC 9207), exchanges the code, and removes the code from the address bar. The browser keeps tokens in memory only, so a reload logs in again; a refresh token in `localStorage` would be readable by any injected script.

Token requests follow no redirects and are not retried, and every endpoint must be HTTPS (plain HTTP only to loopback). `OAuthException.error` is the provider's error code; messages never include tokens or the provider's error description. The ID token is passed through unverified; verify it with `Oidc.verifier(issuer).withAudience(clientId)` before trusting its claims.

An async request filter (`HttpClientConfig.withAsyncRequestFilter`) runs on each attempt. The sync client waits for it on the JVM and Scala Native, and refuses it on Scala.js; use the async client there.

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

The time checks allow 60 seconds of clock difference. Change it with `withClockSkewSeconds`. When a check fails, `verify` throws a `JwtException`, whose `code` says which check failed: `Malformed`, `UnsupportedAlgorithm`, `NoMatchingKey`, `InvalidSignature`, `Expired`, `NotYetValid`, `InvalidIssuer`, `InvalidAudience`, or (for `JwksVerifier`) `KeyFetchFailed`. Its message never contains the token, so you can log it.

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
| `stringClaim(name)` | A string claim, such as `email` |
| `stringsClaim(name)` | A string or a string array, such as `groups` |
| `claim(name)` | Any claim, as a `JSONValue` |

`Jwt.toString` shows the algorithm, `kid`, issuer, and subject only, so logging a verified token does not print the token or other claims. Likewise, `JwtKey.hs256(...).toString` hides the secret.
