/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.auth

import wvlet.uni.http.Http
import wvlet.uni.io.FileSystem
import wvlet.uni.http.HttpException
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpMaxRetryException
import wvlet.uni.http.HttpResponse
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.RequestAttribute
import wvlet.uni.http.RequestAttributes
import wvlet.uni.http.rpc.RPCClient
import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.http.Response
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest
import wvlet.uni.util.Base64
import wvlet.uni.util.Sha256

/** An RPC service that reads the identity an [[AuthFilter]] stored */
trait IdentityApi:
  def whoAmI(attrs: RequestAttributes): String

object IdentityApi:
  val Subject: RequestAttribute[String] = RequestAttribute("subject")

class IdentityApiImpl extends IdentityApi:
  def whoAmI(attrs: RequestAttributes): String = attrs.get(IdentityApi.Subject).getOrElse("-")

/**
  * Discovery and key fetching against an in-process fake identity provider. Runs on the JVM and
  * Node.js (see the subclasses in `.jvm` and `.js`); Scala Native covers the same cache logic in
  * [[JwksTest]].
  */
abstract class OidcFakeIdpSuite extends UniTest:

  /** A provider's discovery document and JWK Set, which a test can change while it runs */
  private class FakeIdp:
    @volatile
    var port: Int = 0

    @volatile
    var documentIssuer: Option[String] = None

    @volatile
    var keys: String = AuthTestKeys.jwks(AuthTestKeys.rsaJwk("k1"))

    @volatile
    var cacheControl: String = "public, max-age=3600"

    @volatile
    var jwksPath: String = "/jwks"

    @volatile
    var discoveryRequests: Int = 0

    @volatile
    var jwksRequests: Int = 0

    /** The PKCE challenge of the code `c1`, as the authorization endpoint would keep it */
    @volatile
    var codeChallenge: String = ""

    /** Errors the token endpoint answers to device-code polls before approving */
    @volatile
    var devicePolls: List[String] = Nil

    @volatile
    var deviceTokenRequests: Int = 0

    @volatile
    var refreshTokens: Set[String] = Set("r1")

    @volatile
    var refreshRequests: Int = 0

    def issuer: String = s"http://localhost:${port}"

    private def error(code: String): Response = Response
      .badRequest
      .withJsonContent(s"""{"error":"${code}","error_description":"secret detail"}""")

    private def tokens(refreshToken: String): Response = Response
      .ok
      .withJsonContent(
        s"""{"access_token":"${AuthTestKeys.token(
            issuer,
            "k1",
            now = now
          )}","token_type":"Bearer","expires_in":3600,"refresh_token":"${refreshToken}"}"""
      )

    private def token(form: Map[String, String]): Response =
      form.getOrElse("grant_type", "") match
        case "authorization_code" =>
          val verified =
            form.get("code").contains("c1") &&
              form
                .get("code_verifier")
                .exists(v => Base64.encodeUrl(Sha256.digest(v)) == codeChallenge) &&
              form.get("client_id").contains("my-app") &&
              form.get("redirect_uri").contains("http://localhost:9/callback")
          if verified then
            tokens("r1")
          else
            error("invalid_grant")
        case DeviceLogin.GrantType if form.get("device_code").contains("d1") =>
          deviceTokenRequests += 1
          devicePolls match
            case next :: rest =>
              devicePolls = rest
              error(next)
            case Nil =>
              tokens("r1")
        case "refresh_token" =>
          refreshRequests += 1
          form.get("refresh_token").filter(refreshTokens.contains) match
            case Some(rt) =>
              val rotated = s"r${refreshRequests + 1}"
              refreshTokens = refreshTokens - rt + rotated
              tokens(rotated)
            case None =>
              error("invalid_grant")
        case _ =>
          error("unsupported_grant_type")

    private def form(req: Request): Map[String, String] =
      Request
        .parseQueryString(req.content.toContentString)
        .view
        .mapValues(_.headOption.getOrElse(""))
        .toMap

    def handle(req: Request): Response =
      req.path match
        case "/.well-known/openid-configuration" =>
          discoveryRequests += 1
          Response
            .ok
            .withJsonContent(
              s"""{"issuer":"${documentIssuer.getOrElse(
                  issuer
                )}","jwks_uri":"${issuer}${jwksPath}","token_endpoint":"${issuer}/token","authorization_endpoint":"${issuer}/authorize","device_authorization_endpoint":"${issuer}/device"}"""
            )
        case "/jwks" =>
          jwksRequests += 1
          Response.ok.withJsonContent(keys).setHeader(HttpHeader.CacheControl, cacheControl)
        case "/moved" =>
          Response.redirect(s"${issuer}/jwks")
        case "/token" =>
          token(form(req))
        case "/device" =>
          Response
            .ok
            .withJsonContent(
              s"""{"device_code":"d1","user_code":"WDJB-MJHT","verification_uri":"${issuer}/activate","expires_in":600,"interval":1}"""
            )
        case _ =>
          Response.notFound

  end FakeIdp

  private val now = 1700000000L

  private def withIdp[A](body: FakeIdp => Rx[A]): Rx[A] =
    val idp = FakeIdp()
    Http
      .server
      .withPort(0)
      .withHandler(idp.handle)
      .startAndAwait { server =>
        idp.port = server.localPort
        body(idp)
      }

  private def verifier(idp: FakeIdp): JwksVerifier = Oidc
    .verifier(idp.issuer)
    .withAudience("my-api")
    .withClock(() => now * 1000)

  private def failsWithKeyFetch(rx: Rx[Jwt]): Rx[Unit] = rx
    .map(_ => fail("expected KeyFetchFailed"))
    .recover { case e: JwtException =>
      e.code shouldBe JwtErrorCode.KeyFetchFailed
    }

  test("discover the provider, fetch its keys, and cache them") {
    withIdp { idp =>
      val v = verifier(idp)
      v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now))
        .flatMap { jwt =>
          jwt.subject shouldBe Some("alice")
          jwt.issuer shouldBe Some(idp.issuer)
          v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now))
        }
        .map { _ =>
          idp.discoveryRequests shouldBe 1
          idp.jwksRequests shouldBe 1
        }
    }
  }

  test("follow a key rotation") {
    withIdp { idp =>
      var clock = now * 1000
      val v     = verifier(idp).withClock(() => clock)
      v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now))
        .flatMap { _ =>
          idp.keys = AuthTestKeys.jwks(AuthTestKeys.rsaJwk("k1"), AuthTestKeys.rsaJwk("k2"))
          clock += 301 * 1000
          v.verify(AuthTestKeys.token(idp.issuer, "k2", now = now + 301))
        }
        .map { jwt =>
          jwt.keyId shouldBe Some("k2")
          idp.discoveryRequests shouldBe 1
          idp.jwksRequests shouldBe 2
        }
    }
  }

  test("refetch the keys when Cache-Control max-age passes") {
    withIdp { idp =>
      idp.cacheControl = "max-age=120"
      var clock = now * 1000
      val v     = verifier(idp).withClock(() => clock)
      v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now))
        .flatMap { _ =>
          clock += 121 * 1000
          v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now + 121))
        }
        .map { _ =>
          idp.jwksRequests shouldBe 2
        }
    }
  }

  test("refuse a discovery document for another issuer") {
    withIdp { idp =>
      idp.documentIssuer = Some("https://evil.example.com")
      failsWithKeyFetch(verifier(idp).verify(AuthTestKeys.token(idp.issuer, "k1", now = now))).map(
        _ => idp.jwksRequests shouldBe 0
      )
    }
  }

  test("do not follow redirects") {
    withIdp { idp =>
      idp.jwksPath = "/moved"
      failsWithKeyFetch(verifier(idp).verify(AuthTestKeys.token(idp.issuer, "k1", now = now))).map(
        _ => idp.jwksRequests shouldBe 0
      )
    }
  }

  test("discover again when the key set URL stops working") {
    withIdp { idp =>
      idp.jwksPath = "/gone"
      var clock = now * 1000
      val v     = verifier(idp).withClock(() => clock)
      failsWithKeyFetch(v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now)))
        .flatMap { _ =>
          idp.jwksPath = "/jwks"
          clock += 11 * 1000
          v.verify(AuthTestKeys.token(idp.issuer, "k1", now = now + 11))
        }
        .map { jwt =>
          jwt.subject shouldBe Some("alice")
          idp.discoveryRequests shouldBe 2
        }
    }
  }

  test("Jwks.verifier without discovery") {
    withIdp { idp =>
      Jwks
        .verifier(s"${idp.issuer}/jwks")
        .withIssuer(idp.issuer)
        .withAudience("my-api")
        .withClock(() => now * 1000)
        .verify(AuthTestKeys.token(idp.issuer, "k1", now = now))
        .map { jwt =>
          jwt.subject shouldBe Some("alice")
          idp.discoveryRequests shouldBe 0
        }
    }
  }

  /** A server whose handler answers with the caller's subject, behind an AuthFilter for `idp` */
  private def withProtectedServer[A](idp: FakeIdp)(body: String => Rx[A]): Rx[A] =
    val subject = RequestAttribute[String]("subject")
    val auth    = AuthFilter(subject, verifier(idp))(_.subject.getOrElse("")).withPublicPaths(
      "/assets"
    )
    Http
      .server
      .withPort(0)
      .withFilter(auth)
      .withHandler(req => Response.ok.withTextContent(req.attribute(subject).getOrElse("-")))
      .startAndAwait(server => body(s"http://localhost:${server.localPort}"))

  // Error statuses come back as exceptions that carry the response
  private def get(url: String, token: Option[String] = None): Rx[HttpResponse] =
    val req = token.foldLeft(Request.get(url))((r, t) => r.withBearerToken(t))
    AuthHttp
      .client
      .newAsyncClient
      .send(req)
      .recover {
        case e: HttpMaxRetryException =>
          e.response
        case e: HttpException if e.response.isDefined =>
          e.response.get
      }

  test("AuthFilter: authenticate requests with the provider's keys") {
    withIdp { idp =>
      withProtectedServer(idp) { base =>
        get(s"${base}/api", Some(AuthTestKeys.token(idp.issuer, "k1", now = now)))
          .flatMap { r =>
            r.status shouldBe HttpStatus.Ok_200
            r.contentAsString shouldBe Some("alice")
            get(s"${base}/api")
          }
          .flatMap { r =>
            r.status shouldBe HttpStatus.Unauthorized_401
            r.header(HttpHeader.WWWAuthenticate) shouldBe Some("""Bearer realm="api"""")
            get(s"${base}/assets/app.js")
          }
          .map { r =>
            r.status shouldBe HttpStatus.Ok_200
            r.contentAsString shouldBe Some("-")
          }
      }
    }
  }

  test("AuthFilter: answer 503 when the provider's keys can't be fetched") {
    withIdp { idp =>
      idp.jwksPath = "/gone"
      withProtectedServer(idp) { base =>
        get(s"${base}/api", Some(AuthTestKeys.token(idp.issuer, "k1", now = now))).map { r =>
          r.status shouldBe HttpStatus.ServiceUnavailable_503
          val body = r.contentAsString.getOrElse("")
          body shouldContain AuthFilter.IdentityProviderUnavailable
          body shouldNotContain "jwks"
        }
      }
    }
  }

  test("AuthFilter: RPC methods read the identity") {
    withIdp { idp =>
      val auth = AuthFilter(IdentityApi.Subject, verifier(idp))(_.subject.getOrElse(""))
      Http
        .server
        .withPort(0)
        .withFilter(auth)
        .withRPCHandler(RPCRouter.of[IdentityApi](IdentityApiImpl()))
        .startAndAwait { server =>
          val token = AuthTestKeys.token(idp.issuer, "k1", now = now)
          val http  =
            AuthHttp
              .client
              .withBaseUri(s"http://localhost:${server.localPort}")
              .withRequestFilter(_.withBearerToken(token))
              .newAsyncClient
          RPCClient.of[IdentityApi].newAsyncClient(http).call[String]("whoAmI")
        }
        .map { subject =>
          subject shouldBe "alice"
        }
    }
  }

  test("Oidc.discover") {
    withIdp { idp =>
      Oidc
        .discover(idp.issuer)
        .map { m =>
          m.jwksUri shouldBe s"${idp.issuer}/jwks"
          m.tokenEndpoint shouldBe Some(s"${idp.issuer}/token")
        }
    }
  }

  private def oauthClient(idp: FakeIdp): Rx[OAuthClient] = OAuthClient
    .discover(idp.issuer, "my-app")
    .map(_.withPollUnitMillis(10))

  private def failsWith(error: String)(rx: Rx[?]): Rx[Unit] = rx
    .map(_ => fail(s"expected ${error}"))
    .recover { case e: OAuthException =>
      e.error shouldBe error
      e.getMessage shouldNotContain "secret detail"
    }

  test("OAuthClient.discover reads the login endpoints") {
    withIdp { idp =>
      oauthClient(idp).map { c =>
        c.tokenEndpoint shouldBe s"${idp.issuer}/token"
        c.authorizationEndpoint shouldBe Some(s"${idp.issuer}/authorize")
        c.deviceAuthorizationEndpoint shouldBe Some(s"${idp.issuer}/device")
        c.issuer shouldBe Some(idp.issuer)
      }
    }
  }

  private def authorize(idp: FakeIdp, client: OAuthClient): AuthorizationRequest =
    val req   = client.authorizationRequest("http://localhost:9/callback")
    val query = Request.parseQueryString(req.url.dropWhile(_ != '?').drop(1))
    idp.codeChallenge = query("code_challenge").head
    req

  test("exchange an authorization code with the PKCE verifier") {
    withIdp { idp =>
      oauthClient(idp)
        .flatMap { client =>
          val req = authorize(idp, client)
          client.completeAuthorization(
            req,
            s"http://localhost:9/callback?code=c1&state=${req.state}&iss=${idp.issuer}"
          )
        }
        .map { tokens =>
          tokens.refreshToken shouldBe Some("r1")
          tokens.expiresAtMillis.isDefined shouldBe true
        }
    }
  }

  test("refuse a code exchanged with another verifier") {
    withIdp { idp =>
      oauthClient(idp).flatMap { client =>
        val req   = authorize(idp, client)
        val other = AuthorizationRequest(req.url, req.redirectUri, req.state, OAuth.randomToken())
        failsWith("invalid_grant")(
          client.completeAuthorization(
            other,
            s"http://localhost:9/callback?code=c1&state=${req.state}"
          )
        )
      }
    }
  }

  test("device login waits through authorization_pending and slow_down") {
    withIdp { idp =>
      idp.devicePolls = List("authorization_pending", "slow_down", "authorization_pending")
      oauthClient(idp)
        .flatMap(_.deviceLogin())
        .flatMap { login =>
          login.userCode shouldBe "WDJB-MJHT"
          login.verificationUri shouldBe s"${idp.issuer}/activate"
          login.toString shouldNotContain "d1"
          login.tokens
        }
        .map { tokens =>
          tokens.refreshToken shouldBe Some("r1")
          idp.deviceTokenRequests shouldBe 4
        }
    }
  }

  test("device login stops when the user declines") {
    withIdp { idp =>
      idp.devicePolls = List("authorization_pending", "access_denied")
      failsWith(OAuthException.AccessDenied)(
        oauthClient(idp).flatMap(_.deviceLogin()).flatMap(_.tokens)
      )
    }
  }

  test("TokenStore refreshes an expired token, keeps the rotated one, and attaches it") {
    withIdp { idp =>
      withProtectedServer(idp) { base =>
        oauthClient(idp).flatMap { client =>
          val store = client.tokenStore
          store.save(OAuthTokens("expired", expiresAtMillis = Some(0L), refreshToken = Some("r1")))
          val http =
            Http
              .client
              .noRetry
              .withBaseUri(base)
              .withAsyncRequestFilter(store.bearerFilter(base))
              .newAsyncClient
          http
            .send(Request.get("/api"))
            .flatMap { r =>
              r.contentAsString shouldBe Some("alice")
              http.send(Request.get("/api"))
            }
            .map { r =>
              r.contentAsString shouldBe Some("alice")
              idp.refreshRequests shouldBe 1
              store.tokens.flatMap(_.refreshToken) shouldBe Some("r2")
            }
        }
      }
    }
  }

  test("TokenStore asks for a new login when the provider refuses the refresh token") {
    withIdp { idp =>
      idp.refreshTokens = Set.empty
      oauthClient(idp).flatMap { client =>
        val store = client.tokenStore
        store.save(OAuthTokens("expired", expiresAtMillis = Some(0L), refreshToken = Some("r1")))
        failsWith(OAuthException.LoginRequired)(store.accessToken).map { _ =>
          store.hasTokens shouldBe false
        }
      }
    }
  }

  test("TokenStore picks up tokens another process refreshed in the shared file") {
    withIdp { idp =>
      val dir  = FileSystem.createTempDirectory("uni-tokens")
      val path = dir.resolve("tokens.json").path
      oauthClient(idp)
        .flatMap { client =>
          val first = client.tokenStore.withFile(path)
          first.save(OAuthTokens("expired", expiresAtMillis = Some(0L), refreshToken = Some("r1")))
          // Loaded the expired tokens before the other process refreshed
          val second = client.tokenStore.withFile(path)
          second.hasTokens shouldBe true
          first
            .accessToken
            .flatMap(_ => second.accessToken)
            .map { _ =>
              idp.refreshRequests shouldBe 1
              second.tokens.flatMap(_.refreshToken) shouldBe Some("r2")
            }
        }
        .transform { result =>
          FileSystem.deleteRecursively(dir)
          result.get
        }
    }
  }

  test("send the token only to the API's origin") {
    // localhost and 127.0.0.1 are different origins
    Http
      .server
      .withPort(0)
      .withHandler(req =>
        Response.ok.withTextContent(req.header(HttpHeader.Authorization).getOrElse("none"))
      )
      .startAndAwait { server =>
        val base  = s"http://localhost:${server.localPort}"
        val store = OAuthClient("my-app", s"${base}/token").tokenStore
        store.save(OAuthTokens("t1"))
        val http =
          Http.client.noRetry.withAsyncRequestFilter(store.bearerFilter(base)).newAsyncClient
        http
          .send(Request.get(s"${base}/echo"))
          .flatMap { r =>
            r.contentAsString shouldBe Some("Bearer t1")
            http.send(Request.get(s"http://127.0.0.1:${server.localPort}/echo"))
          }
          .map { r =>
            r.contentAsString shouldBe Some("none")
          }
      }
  }

end OidcFakeIdpSuite
