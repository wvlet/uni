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

import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.RxRunner
import wvlet.uni.test.UniTest

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success
import scala.util.Try

/** JWK parsing, discovery checks, and the key cache, with a fake fetch in place of HTTP */
class JwksTest extends UniTest:
  private val issuer = "https://idp.example.com"
  private val start  = 1700000000L * 1000

  private def jwk(json: String): Option[JwtKey] = Jwk.parseKey(
    JSON.parse(json).asInstanceOf[JSONObject]
  )

  test("RSA and EC P-256 JWKs") {
    jwk(AuthTestKeys.rsaJwk("k1")) shouldMatch { case Some(k: JwtKey.Rs256) =>
      k.keyId shouldBe Some("k1")
    }
    // RFC 7515 A.3
    jwk(
      """{"kty":"EC","crv":"P-256","x":"f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU","y":"x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0"}"""
    ) shouldMatch { case Some(k: JwtKey.Es256) =>
      k.keyId shouldBe None
    }
  }

  test("keys the verifier can't use are skipped") {
    val rsa = AuthTestKeys.rsaJwk("k1")
    Seq(
      rsa.replace(""""use":"sig"""", """"use":"enc""""),
      rsa.replace(""""alg":"RS256"""", """"alg":"RS512""""),
      rsa.replace(""""alg":"RS256"""", """"alg":"HS256""""),
      """{"kty":"oct","k":"AyM1SysPpbyDfgZld3umj1qzKObwVMkoqQ-EstJQLr_T-1qS0gZH75aKtMN3Yj0iPS4hcgUuTwjAzZr1Z9CAow"}""",
      """{"kty":"EC","crv":"P-384","x":"AA","y":"AA"}""",
      // Too weak for JwtKey.rs256, and a point off the curve
      """{"kty":"RSA","n":"AQAB","e":"AQAB"}""",
      """{"kty":"EC","crv":"P-256","x":"AA","y":"AA"}""",
      """{"kty":"RSA","e":"AQAB"}"""
    ).foreach { json =>
      jwk(json) shouldBe None
    }
    val set = Jwk.parseKeySet(
      AuthTestKeys.jwks(rsa, """{"kty":"oct","k":"AA"}""", AuthTestKeys.rsaJwk("k2"))
    )
    set.flatMap(_.keyId) shouldBe Seq("k1", "k2")
  }

  test("a document that is not a JWK Set") {
    Seq("""{"kid":"x"}""", "[]", "not json").foreach { json =>
      intercept[JwtException] {
        Jwk.parseKeySet(json)
      }.code shouldBe JwtErrorCode.KeyFetchFailed
    }
  }

  test("Cache-Control max-age") {
    AuthHttp.maxAgeSeconds(None) shouldBe None
    AuthHttp.maxAgeSeconds(Some("public, max-age=3600")) shouldBe Some(3600L)
    AuthHttp.maxAgeSeconds(Some("Max-Age=\"120\", must-revalidate")) shouldBe Some(120L)
    AuthHttp.maxAgeSeconds(Some("max-age=60, no-cache")) shouldBe Some(0L)
    AuthHttp.maxAgeSeconds(Some("no-store")) shouldBe Some(0L)
    AuthHttp.maxAgeSeconds(Some("max-age=soon")) shouldBe None
  }

  test("HTTPS, or plain HTTP to loopback only") {
    Seq(
      "https://idp.example.com",
      "http://localhost:8080/jwks",
      "http://127.0.0.1/x",
      "http://[::1]:9000/",
      "http://127.1:8080/"
    ).foreach { uri =>
      AuthHttp.isSecure(uri) shouldBe true
    }
    Seq(
      "http://idp.example.com",
      "http://localhost.evil.com/",
      "http://127.0.0.1@evil.com/",
      "http://127.idp.example.com/",
      "http://127.0.0.1.evil.com/",
      "ftp://localhost/",
      "file:///etc/keys"
    ).foreach { uri =>
      AuthHttp.isSecure(uri) shouldBe false
    }
    intercept[IllegalArgumentException] {
      Oidc.verifier("http://idp.example.com")
    }
    intercept[IllegalArgumentException] {
      Jwks.verifier("http://idp.example.com/jwks")
    }
  }

  test("discovery URL and document checks") {
    Oidc.discoveryUri("https://a.example.com/") shouldBe
      "https://a.example.com/.well-known/openid-configuration"
    Oidc.discoveryUri("https://a.example.com/tenant/v2.0") shouldBe
      "https://a.example.com/tenant/v2.0/.well-known/openid-configuration"
    val doc =
      s"""{"issuer":"${issuer}","jwks_uri":"${issuer}/keys","token_endpoint":"${issuer}/token"}"""
    val m = Oidc.parseMetadata(issuer, doc)
    m.jwksUri shouldBe s"${issuer}/keys"
    m.tokenEndpoint shouldBe Some(s"${issuer}/token")
    m.deviceAuthorizationEndpoint shouldBe None
    Seq(
      doc.replace(s""""issuer":"${issuer}"""", s""""issuer":"${issuer}/""""),
      s"""{"issuer":"${issuer}"}""",
      s"""{"issuer":"${issuer}","jwks_uri":"http://idp.example.com/keys"}""",
      "[]"
    ).foreach { d =>
      intercept[JwtException] {
        Oidc.parseMetadata(issuer, d)
      }.code shouldBe JwtErrorCode.KeyFetchFailed
    }
  }

  /** A key set served by a fake fetch, with a clock the test moves */
  private class Fixture:
    var now: Long                      = start
    var fetches: Int                   = 0
    var served: Seq[JwtKey]            = Seq(key("k1"))
    var maxAge: Option[Long]           = None
    var failing: Boolean               = false
    var pending: Option[Promise[Unit]] = None

    def key(kid: String): JwtKey =
      Jwk.parseKey(JSON.parse(AuthTestKeys.rsaJwk(kid)).asInstanceOf[JSONObject]).get

    private def fetch(): Rx[RemoteKeySet.Fetched] =
      fetches += 1
      val result =
        if failing then
          Rx.exception(RemoteKeySet.fetchFailed("down"))
        else
          Rx.single(RemoteKeySet.Fetched(served, maxAge))
      pending match
        case Some(p) =>
          Rx.future(p.future)(using ExecutionContext.parasitic).flatMap(_ => result)
        case None =>
          result

    val verifier = JwksVerifier(
      RemoteKeySet(() => fetch(), RemoteKeySet.Settings(clock = () => now)),
      Jwt.verifier.withIssuer(issuer).withAudience("my-api").withClock(() => now)
    )

    def advance(seconds: Long): Unit = now += seconds * 1000

    /** Verifies a token signed with `kid`; every fetch here completes synchronously */
    def verify(kid: String): Try[Jwt] = await(
      verifier.verify(AuthTestKeys.token(issuer, kid, now = now / 1000))
    )

  end Fixture

  private def await[A](rx: Rx[A]): Try[A] =
    var result: Option[Try[A]] = None
    RxRunner.run(rx) {
      case OnNext(v) =>
        result = Some(Success(v.asInstanceOf[A]))
      case OnFailure(e) =>
        result = Some(Failure(e))
      case _ =>
    }
    result.getOrElse(fail("the verification did not complete"))

  private def code(t: Try[?]): Option[JwtErrorCode] =
    t match
      case Failure(e: JwtException) =>
        Some(e.code)
      case _ =>
        None

  test("keys are fetched once and cached") {
    val f = Fixture()
    f.verify("k1").map(_.subject) shouldBe Success(Some("alice"))
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 1
  }

  test("an unknown kid refetches at most once per interval") {
    val f = Fixture()
    f.verify("k1").isSuccess shouldBe true
    // The provider rotates in k2 some time after the first fetch
    f.advance(301)
    f.served = Seq(f.key("k1"), f.key("k2"))
    f.verify("k2").isSuccess shouldBe true
    f.fetches shouldBe 2
    // A made-up kid right after a fetch causes no request
    code(f.verify("k3")) shouldBe Some(JwtErrorCode.NoMatchingKey)
    code(f.verify("k4")) shouldBe Some(JwtErrorCode.NoMatchingKey)
    f.fetches shouldBe 2
    f.advance(301)
    code(f.verify("k3")) shouldBe Some(JwtErrorCode.NoMatchingKey)
    f.fetches shouldBe 3
  }

  test("keys expire per max-age, clamped to at least a minute") {
    val f = Fixture()
    f.maxAge = Some(120)
    f.verify("k1").isSuccess shouldBe true
    f.advance(119)
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 1
    f.advance(2)
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 2
    // no-cache counts as 0 and is raised to the 60 s minimum
    f.maxAge = Some(0)
    f.advance(121)
    f.verify("k1").isSuccess shouldBe true
    f.advance(59)
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 3
  }

  test("the last keys stay in use during an outage, for a bounded time") {
    val f = Fixture()
    f.maxAge = Some(60)
    f.verify("k1").isSuccess shouldBe true
    f.failing = true
    f.advance(61)
    f.verify("k1").isSuccess shouldBe true
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 2
    f.advance(24 * 3600)
    code(f.verify("k1")) shouldBe Some(JwtErrorCode.KeyFetchFailed)
    f.fetches shouldBe 3
    // With no usable keys left, retry as soon as a cold start would
    f.failing = false
    f.advance(11)
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 4
  }

  test("a failed cold start is retried after a short wait") {
    val f = Fixture()
    f.failing = true
    code(f.verify("k1")) shouldBe Some(JwtErrorCode.KeyFetchFailed)
    code(f.verify("k1")) shouldBe Some(JwtErrorCode.KeyFetchFailed)
    f.fetches shouldBe 1
    f.failing = false
    f.advance(11)
    f.verify("k1").isSuccess shouldBe true
    f.fetches shouldBe 2
  }

  test("concurrent verifies share one fetch") {
    val f = Fixture()
    val p = Promise[Unit]()
    f.pending = Some(p)
    val results = Seq.newBuilder[Try[Jwt]]
    val token   = AuthTestKeys.token(issuer, "k1", now = f.now / 1000)
    (1 to 20).foreach { _ =>
      RxRunner.run(f.verifier.verify(token)) {
        case OnNext(v) =>
          results += Success(v.asInstanceOf[Jwt])
        case OnFailure(e) =>
          results += Failure(e)
        case _ =>
      }
    }
    results.result().isEmpty shouldBe true
    p.success(())
    results.result().size shouldBe 20
    results.result().forall(_.isSuccess) shouldBe true
    f.fetches shouldBe 1
  }

  test("verify needs an issuer and an audience, like JwtVerifier") {
    val f = Fixture()
    val v = JwksVerifier(f.verifier.keySet, Jwt.verifier.withIssuer(issuer))
    await(v.verify(AuthTestKeys.token(issuer, "k1"))) shouldMatch {
      case Failure(_: IllegalStateException) =>
    }
    f.fetches shouldBe 0
  }

end JwksTest
