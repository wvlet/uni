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

    def issuer: String = s"http://localhost:${port}"

    def handle(req: Request): Response =
      req.path match
        case "/.well-known/openid-configuration" =>
          discoveryRequests += 1
          Response
            .ok
            .withJsonContent(
              s"""{"issuer":"${documentIssuer.getOrElse(
                  issuer
                )}","jwks_uri":"${issuer}${jwksPath}","token_endpoint":"${issuer}/token"}"""
            )
        case "/jwks" =>
          jwksRequests += 1
          Response.ok.withJsonContent(keys).setHeader(HttpHeader.CacheControl, cacheControl)
        case "/moved" =>
          Response.redirect(s"${issuer}/jwks")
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

end OidcFakeIdpSuite
