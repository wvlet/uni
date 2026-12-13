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
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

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
