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

import wvlet.uni.http.HttpHeader
import wvlet.uni.http.HttpOrigin
import wvlet.uni.http.Request
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest
import wvlet.uni.util.Base64
import wvlet.uni.util.Sha256

/** Login logic that needs no provider; the fake-IdP suite covers the HTTP exchanges */
class OAuthTest extends UniTest:
  private val client = OAuthClient("my-app", "https://idp.example.com/token")
    .withAuthorizationEndpoint("https://idp.example.com/authorize")
    .withIssuer("https://idp.example.com")

  private def query(url: String): Map[String, String] =
    Request.parseQueryString(url.dropWhile(_ != '?').drop(1)).view.mapValues(_.head).toMap

  test("authorization request with a PKCE S256 challenge") {
    val req = client.authorizationRequest(
      "https://app.example.com/callback",
      Seq("openid", "offline_access"),
      Map("audience" -> "my-api")
    )
    req.url.startsWith("https://idp.example.com/authorize?") shouldBe true
    val q = query(req.url)
    q("response_type") shouldBe "code"
    q("client_id") shouldBe "my-app"
    q("redirect_uri") shouldBe "https://app.example.com/callback"
    q("scope") shouldBe "openid offline_access"
    q("audience") shouldBe "my-api"
    q("state") shouldBe req.state
    q("code_challenge_method") shouldBe "S256"
    q("code_challenge") shouldBe Base64.encodeUrl(Sha256.digest(req.codeVerifier))
    q.contains("code_verifier") shouldBe false
    req.codeVerifier.length shouldBe 43
    req.toString shouldNotContain req.state
    req.toString shouldNotContain req.codeVerifier
    // Each request gets its own state and verifier
    val other = client.authorizationRequest("https://app.example.com/callback")
    (other.state != req.state) shouldBe true
    (other.codeVerifier != req.codeVerifier) shouldBe true
  }

  test("an authorization request survives a round trip through JSON") {
    val req  = client.authorizationRequest("https://app.example.com/callback")
    val back = AuthorizationRequest.fromJSON(req.toJSON)
    back.map(_.state) shouldBe Some(req.state)
    back.map(_.codeVerifier) shouldBe Some(req.codeVerifier)
    back.map(_.redirectUri) shouldBe Some(req.redirectUri)
    AuthorizationRequest.fromJSON("[]") shouldBe None
    AuthorizationRequest.fromJSON("not json") shouldBe None
  }

  test("refuse parameters the client sets and endpoints that aren't HTTPS") {
    intercept[IllegalArgumentException] {
      client.authorizationRequest("https://app.example.com/cb", params = Map("state" -> "x"))
    }
    intercept[IllegalArgumentException] {
      client.authorizationRequest("http://app.example.com/cb")
    }
    intercept[IllegalArgumentException] {
      client
        .withAuthorizationEndpoint("http://idp.example.com/authorize")
        .authorizationRequest("https://app.example.com/cb")
    }
    intercept[IllegalArgumentException] {
      client.noAuthorizationEndpoint().authorizationRequest("https://app.example.com/cb")
    }
    // Loopback HTTP is allowed, as for native apps' redirect URIs
    client.authorizationRequest("http://127.0.0.1:8123/cb").redirectUri shouldBe
      "http://127.0.0.1:8123/cb"
  }

  private def failsWith(error: String)(rx: Rx[?]): Rx[Unit] = rx
    .map(_ => fail(s"expected ${error}"))
    .recover { case e: OAuthException =>
      e.error shouldBe error
    }

  test("refuse an authorization response for another request") {
    val req = client.authorizationRequest("https://app.example.com/callback")
    failsWith(OAuthException.InvalidState)(
      client.completeAuthorization(req, "https://app.example.com/callback?code=c1&state=other")
    )
  }

  test("refuse an authorization response without state") {
    val req = client.authorizationRequest("https://app.example.com/callback")
    failsWith(OAuthException.InvalidState)(
      client.completeAuthorization(req, "https://app.example.com/callback?code=c1")
    )
  }

  test("report the provider's error from the authorization response") {
    val req = client.authorizationRequest("https://app.example.com/callback")
    failsWith(OAuthException.AccessDenied)(
      client.completeAuthorization(
        req,
        s"https://app.example.com/callback?error=access_denied&state=${req.state}"
      )
    )
  }

  test("refuse an authorization response from another issuer (RFC 9207)") {
    val req = client.authorizationRequest("https://app.example.com/callback")
    failsWith(OAuthException.InvalidResponse)(
      client.completeAuthorization(
        req,
        s"https://app.example.com/callback?code=c1&state=${req.state}&iss=https://evil.example.com"
      )
    )
  }

  test("a provider error code that isn't a plain code is not echoed") {
    OAuth.providerError("invalid_grant").error shouldBe "invalid_grant"
    val e = OAuth.providerError("<script>alert(1)</script>")
    e.error shouldBe OAuthException.InvalidResponse
    e.getMessage shouldNotContain "script"
  }

  test("parse token responses") {
    val t = OAuth.parseTokens(
      """{"access_token":"a1","token_type":"bearer","expires_in":"3600","refresh_token":"r1","id_token":"i1","scope":"openid"}""",
      1000L,
      None
    )
    t.accessToken shouldBe "a1"
    t.expiresAtMillis shouldBe Some(1000L + 3600 * 1000)
    t.refreshToken shouldBe Some("r1")
    t.idToken shouldBe Some("i1")
    t.scope shouldBe Some("openid")
    // A refresh answer without a new refresh token keeps the old one (RFC 6749 6)
    OAuth
      .parseTokens("""{"access_token":"a2","token_type":"Bearer"}""", 0L, Some("r1"))
      .refreshToken shouldBe Some("r1")
    intercept[OAuthException] {
      OAuth.parseTokens("""{"access_token":"a1","token_type":"DPoP"}""", 0L, None)
    }.error shouldBe OAuthException.InvalidResponse
    intercept[OAuthException] {
      OAuth.parseTokens("""{"token_type":"Bearer"}""", 0L, None)
    }.error shouldBe OAuthException.InvalidResponse
    intercept[OAuthException] {
      OAuth.parseTokens("not json", 0L, None)
    }.error shouldBe OAuthException.InvalidResponse
  }

  test("toString never shows a token") {
    val t = OAuthTokens("access-secret", Some(1L), Some("refresh-secret"), Some("id-secret"))
    t.toString shouldNotContain "secret"
    OAuthTokens.fromJSON(t.toJSON) shouldBe Some(t)
    OAuthTokens.fromJSON("{}") shouldBe None
  }

  test("parse a device authorization response") {
    val login = DeviceLogin.parse(
      client,
      """{"device_code":"dc","user_code":"ABCD-EFGH","verification_url":"https://idp.example.com/device","expires_in":600}""",
      1000L
    )
    login.userCode shouldBe "ABCD-EFGH"
    login.verificationUri shouldBe "https://idp.example.com/device"
    login.intervalSeconds shouldBe 5
    login.expiresAtMillis shouldBe 1000L + 600 * 1000
    login.toString shouldNotContain "dc"
    intercept[OAuthException] {
      DeviceLogin.parse(
        client,
        """{"device_code":"dc","user_code":"U","verification_uri":"http://evil.example.com","expires_in":600}""",
        0L
      )
    }.error shouldBe OAuthException.InvalidResponse
  }

  test("an expired device code stops polling") {
    val login = DeviceLogin(client, "dc", "U", "https://idp.example.com/device", None, 0L, 5)
    failsWith(OAuthException.ExpiredToken)(login.tokens)
  }

  test("TokenStore without tokens asks for a login") {
    val store = client.tokenStore
    store.hasTokens shouldBe false
    failsWith(OAuthException.LoginRequired)(store.accessToken)
  }

  test("TokenStore uses a fresh token without a refresh") {
    val store = client.tokenStore
    store.save(OAuthTokens("a1", expiresAtMillis = Some(System.currentTimeMillis() + 3600 * 1000)))
    store.accessToken.map(_ shouldBe "a1")
  }

  test("bearerFilter attaches the token only to the API's origin") {
    val store = client.tokenStore
    store.save(OAuthTokens("a1"))
    val filter = store.bearerFilter("https://api.example.com/v1")
    filter(Request.get("https://api.example.com:443/v1/x"))
      .flatMap { r =>
        r.header(HttpHeader.Authorization) shouldBe Some("Bearer a1")
        filter(Request.get("https://api.example.com.evil.example/v1/x"))
      }
      .flatMap { r =>
        r.header(HttpHeader.Authorization) shouldBe None
        filter(Request.get("http://api.example.com/v1/x"))
      }
      .map { r =>
        r.header(HttpHeader.Authorization) shouldBe None
      }
  }

  test("HttpOrigin") {
    HttpOrigin.of("https://Example.com/a?b") shouldBe Some("https://example.com:443")
    HttpOrigin.of("http://user:pw@example.com:8080") shouldBe Some("http://example.com:8080")
    HttpOrigin.of("http://[::1]:80/x") shouldBe Some("http://[::1]:80")
    HttpOrigin.of("/relative") shouldBe None
    HttpOrigin.of("ftp://example.com") shouldBe None
    HttpOrigin.of("http://example.com:x") shouldBe None
    HttpOrigin.isSameOrigin("https://a.example/x", "/y") shouldBe true
    HttpOrigin.isSameOrigin("https://a.example/x", "https://a.example:443/y") shouldBe true
    HttpOrigin.isSameOrigin("https://a.example/x", "//b.example/y") shouldBe false
    HttpOrigin.isSameOrigin("https://a.example/x", "/\\b.example/y") shouldBe false
    HttpOrigin.isSameOrigin("https://a.example/x", "https:/b.example") shouldBe false
    HttpOrigin.isSameOrigin("https://a.example/x", "http://a.example/y") shouldBe false
  }

  test("resolve a redirect location against the request URI") {
    val base = "http://a.example/p/q?x=1"
    HttpOrigin.resolve(base, "https://b.example/y") shouldBe "https://b.example/y"
    HttpOrigin.resolve(base, "//b.example/y") shouldBe "http://b.example/y"
    HttpOrigin.resolve(base, "/y?z=2") shouldBe "http://a.example/y?z=2"
    HttpOrigin.resolve(base, "y") shouldBe "http://a.example/p/y"
    HttpOrigin.resolve(base, "../y") shouldBe "http://a.example/y"
    HttpOrigin.resolve(base, "./") shouldBe "http://a.example/p/"
    HttpOrigin.resolve(base, "?z=2") shouldBe "http://a.example/p/q?z=2"
    HttpOrigin.resolve(base, "") shouldBe "http://a.example/p/q?x=1"
    HttpOrigin.resolve("http://h", "x") shouldBe "http://h/x"
    HttpOrigin.resolve("http://h:8080?q", "x") shouldBe "http://h:8080/x"
    HttpOrigin.resolve("/relative", "x") shouldBe "x"
  }

  test("a redirect to another origin drops credential headers") {
    val req = Request
      .get("https://a.example/x")
      .withBearerToken("t")
      .addHeader(HttpHeader.Cookie, "c=1")
      .addHeader(HttpHeader.Accept, "text/plain")
    val same = HttpOrigin.redirectRequest(req, "/y")
    same.header(HttpHeader.Authorization) shouldBe Some("Bearer t")
    val other = HttpOrigin.redirectRequest(req, "https://b.example/y")
    other.header(HttpHeader.Authorization) shouldBe None
    other.header(HttpHeader.Cookie) shouldBe None
    other.header(HttpHeader.Accept) shouldBe Some("text/plain")
  }

  test("TokenStore.withFile saves tokens only the owner can read, and loads them") {
    if FileSystem.isBrowser then
      pending("no file system in a browser")
    val dir  = FileSystem.createTempDirectory("uni-tokens")
    val path = dir.resolve("tokens.json")
    try
      val store = client.tokenStore.withFile(path.path)
      store.hasTokens shouldBe false
      store.save(OAuthTokens("a1", refreshToken = Some("r1")))
      if !IOPath.isWindows then
        FileSystem.permissions(path).toOctalString shouldBe "600"
      client.tokenStore.withFile(path.path).tokens.map(_.refreshToken) shouldBe Some(Some("r1"))
      store.clear()
      FileSystem.exists(path) shouldBe false
      // No temporary files are left behind
      FileSystem.list(dir) shouldBe Seq.empty
    finally
      FileSystem.deleteRecursively(dir)
  }

end OAuthTest
