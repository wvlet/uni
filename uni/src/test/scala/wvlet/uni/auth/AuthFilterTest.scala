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
import wvlet.uni.http.HttpStatus
import wvlet.uni.http.Request
import wvlet.uni.http.RequestAttribute
import wvlet.uni.http.Response
import wvlet.uni.http.RxHttpHandler
import wvlet.uni.http.ServiceException
import wvlet.uni.http.ServiceStatus
import wvlet.uni.json.JSON.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

class AuthFilterTest extends UniTest:
  import AuthFilterTest.*

  private val secret = JwtKey.hs256("0123456789abcdef0123456789abcdef".getBytes("UTF-8"))
  private val now    = 1700000000L

  private def token(sub: String = "user-1", exp: Long = now + 300): String = JwtSigner.hs256(
    secret,
    JSONObject(
      Seq(
        "iss"   -> JSONString("https://idp.example.com"),
        "sub"   -> JSONString(sub),
        "aud"   -> JSONString("wvlet"),
        "email" -> JSONString(s"${sub}@example.com"),
        "exp"   -> JSONLong(exp)
      )
    )
  )

  private val verifier = Jwt
    .verifier
    .withKeys(secret)
    .withIssuer("https://idp.example.com")
    .withAudience("wvlet")
    .withClock(() => now * 1000)

  private val filter =
    AuthFilter(Identity, verifier) { jwt =>
      User(jwt.subject.getOrElse(""), jwt.stringClaim("email"))
    }

  // Answers with the identity the handler sees
  private val handler: RxHttpHandler =
    req =>
      Rx.single(
        Response
          .ok
          .withTextContent(
            req
              .attribute(Identity)
              .map(u => s"${u.id}:${u.email.getOrElse("")}")
              .getOrElse("anonymous")
          )
      )

  private def call(f: AuthFilter[User], req: Request): Rx[Response] = f.apply(req, handler)

  // Runs the calls one after another and collects the responses
  private def all(calls: Seq[Rx[Response]]): Rx[Seq[Response]] =
    calls.foldLeft(Rx.single(Seq.empty[Response]))((acc, rx) => acc.flatMap(s => rx.map(s :+ _)))

  private def bearer(path: String, t: String): Request = Request.get(path).withBearerToken(t)

  test("pass the mapped identity to the handler") {
    call(filter, bearer("/api/data", token())).map { r =>
      r.status shouldBe HttpStatus.Ok_200
      r.contentAsString shouldBe Some("user-1:user-1@example.com")
    }
  }

  test("ask for a token when there is none") {
    call(filter, Request.get("/api/data")).map { r =>
      r.status shouldBe HttpStatus.Unauthorized_401
      r.header(HttpHeader.WWWAuthenticate) shouldBe Some("""Bearer realm="api"""")
    }
  }

  test("treat another scheme as no token") {
    call(filter, Request.get("/api/data").withBasicAuth("u", "p")).map { r =>
      r.status shouldBe HttpStatus.Unauthorized_401
      r.header(HttpHeader.WWWAuthenticate) shouldBe Some("""Bearer realm="api"""")
    }
  }

  test("refuse an invalid token without telling why") {
    val expired = token(exp = now - 3600)
    call(filter.withRealm("wvlet"), bearer("/api/data", expired)).map { r =>
      r.status shouldBe HttpStatus.Unauthorized_401
      r.header(HttpHeader.WWWAuthenticate) shouldBe
        Some("""Bearer realm="wvlet", error="invalid_token"""")
      val body = r.contentAsString.getOrElse("")
      body shouldBe "Unauthorized"
    }
  }

  test("refuse a token signed with another key") {
    val other  = JwtKey.hs256("another secret of at least 32 bytes!!".getBytes("UTF-8"))
    val forged = JwtSigner.hs256(other, JSONObject(Seq("sub" -> JSONString("admin"))))
    call(filter, bearer("/api/data", forged)).map { r =>
      r.status shouldBe HttpStatus.Unauthorized_401
      r.header(HttpHeader.WWWAuthenticate) shouldBe
        Some("""Bearer realm="api", error="invalid_token"""")
    }
  }

  test("answer 400 for a malformed Authorization header") {
    val requests = Seq(
      Request.get("/api/data").withAuthorization("Bearer"),
      Request.get("/api/data").withAuthorization("Bearer a b"),
      Request.get("/api/data").withAuthorization("Bearer <script>"),
      Request
        .get("/api/data")
        .addHeader(HttpHeader.Authorization, s"Bearer ${token()}")
        .addHeader(HttpHeader.Authorization, s"Bearer ${token()}")
    )
    all(requests.map(call(filter, _))).map { responses =>
      responses.map(_.status).distinct shouldBe Seq(HttpStatus.BadRequest_400)
      responses.flatMap(_.header(HttpHeader.WWWAuthenticate)).distinct shouldBe
        Seq("""Bearer realm="api", error="invalid_request"""")
    }
  }

  test("accept a lower-case scheme") {
    call(filter, Request.get("/api/data").withAuthorization(s"bearer ${token()}")).map { r =>
      r.status shouldBe HttpStatus.Ok_200
    }
  }

  test("serve public paths without reading the token") {
    val f = filter.withPublicPaths("/", "/assets", "/health/")
    all(
      Seq(
        call(f, Request.get("/")),
        call(f, Request.get("/assets")),
        call(f, Request.get("/assets/app.js?v=1")),
        call(f, Request.get("/health")),
        // An invalid token is ignored on a public path
        call(f, bearer("/assets/app.js", "garbage"))
      )
    ).map { responses =>
      responses.map(_.status).distinct shouldBe Seq(HttpStatus.Ok_200)
      responses.flatMap(_.contentAsString).distinct shouldBe Seq("anonymous")
    }
  }

  test("public paths match whole raw segments only") {
    val f              = filter.withPublicPaths("/", "/assets")
    val protectedPaths = Seq(
      "/index.html",
      "/assets2/app.js",
      "/%61ssets/data",
      "/assets/%2e%2e/api/data",
      "/assets/../api/data",
      "/assets/./x",
      "/assets//x",
      "//assets",
      "/assets\\..\\api"
    )
    all(protectedPaths.map(p => call(f, Request.get(p)))).map { responses =>
      responses.map(_.status).distinct shouldBe Seq(HttpStatus.Unauthorized_401)
    }
  }

  test("optional paths let requests without Authorization through, but not bad tokens") {
    val f = filter.withOptionalAuthPaths("/api/public")
    all(
      Seq(
        call(f, Request.get("/api/public/info")),
        call(f, bearer("/api/public/info", token("bob"))),
        call(f, bearer("/api/public/info", token(exp = now - 3600))),
        call(f, Request.get("/api/public/info").withAuthorization(s"Token ${token()}")),
        call(f, Request.get("/api/private"))
      )
    ).map { responses =>
      responses.map(r => (r.status, r.contentAsString)) shouldBe
        Seq(
          (HttpStatus.Ok_200, Some("anonymous")),
          (HttpStatus.Ok_200, Some("bob:bob@example.com")),
          (HttpStatus.Unauthorized_401, Some("Unauthorized")),
          (HttpStatus.Unauthorized_401, Some("Unauthorized")),
          (HttpStatus.Unauthorized_401, Some("Unauthorized"))
        )
    }
  }

  test("a custom authenticate function") {
    val f = AuthFilter[User](
      Identity,
      {
        case "opaque-1" =>
          Rx.single(User("svc", None))
        case _ =>
          Rx.exception(ServiceStatus.UNAUTHENTICATED_U13.newException("unknown token"))
      }
    )
    all(Seq(call(f, bearer("/x", "opaque-1")), call(f, bearer("/x", "opaque-2")))).map {
      responses =>
        responses.map(_.status) shouldBe Seq(HttpStatus.Ok_200, HttpStatus.Unauthorized_401)
        responses(0).contentAsString shouldBe Some("svc:")
    }
  }

  test("KeyFetchFailed is a server error") {
    val f = AuthFilter[User](
      Identity,
      _ => Rx.exception(JwtException(JwtErrorCode.KeyFetchFailed, "connection refused to idp"))
    )
    call(f, bearer("/x", "abc"))
      .map(_ => fail("expected a ServiceException"))
      .recover { case e: ServiceException =>
        e.status shouldBe ServiceStatus.UNAVAILABLE_I2
        e.status.httpStatus shouldBe HttpStatus.ServiceUnavailable_503
        e.toResponse.contentAsString.getOrElse("") shouldNotContain "connection refused"
        e.getCause shouldMatch { case c: JwtException =>
          c.code shouldBe JwtErrorCode.KeyFetchFailed
        }
      }
  }

  test("other failures pass through") {
    val f =
      AuthFilter(Identity, verifier) { _ =>
        throw ServiceStatus.PERMISSION_DENIED_U14.newException("not in the allowed group")
      }
    call(f, bearer("/x", token()))
      .map(_ => fail("expected a ServiceException"))
      .recover { case e: ServiceException =>
        e.status shouldBe ServiceStatus.PERMISSION_DENIED_U14
      }
  }

  test("a handler failure is not turned into 401") {
    val failing: RxHttpHandler = _ => Rx.exception(JwtException(JwtErrorCode.Expired, "upstream"))
    filter
      .apply(bearer("/x", token()), failing)
      .map(_ => fail("expected the handler's exception"))
      .recover { case e: JwtException =>
        e.code shouldBe JwtErrorCode.Expired
      }
  }

  test("refuse an unsafe realm and relative paths") {
    intercept[IllegalArgumentException] {
      filter.withRealm("a\"b")
    }
    intercept[IllegalArgumentException] {
      filter.withPublicPaths("assets")
    }
  }

end AuthFilterTest

object AuthFilterTest:
  case class User(id: String, email: Option[String])
  val Identity: RequestAttribute[User] = RequestAttribute("identity")
