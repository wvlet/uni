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
package wvlet.uni.http

import wvlet.uni.auth.IdentityApi
import wvlet.uni.auth.OAuthClient
import wvlet.uni.auth.OAuthTokens
import wvlet.uni.http.rpc.RPCClient
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

/**
  * Redirects followed by the default clients against an in-process server. Runs on the JVM and
  * Node.js (see the subclasses in `.jvm` and `.js`).
  */
abstract class HttpRedirectSuite extends UniTest:

  protected def handle(port: => Int)(req: Request): Response =
    def echo = Response
      .ok
      .withTextContent(
        Seq(
          req.method.toString,
          req.uri,
          req.content.toContentString,
          req.header(HttpHeader.Authorization).getOrElse("-"),
          req.header(HttpHeader.Cookie).getOrElse("-")
        ).mkString("|")
      )
    req.path match
      case "/found" =>
        Response.redirect("/echo")
      case "/dir/relative" =>
        Response.redirect("echo?q=1")
      case "/see-other" =>
        Response.seeOther("/echo")
      case "/temporary" =>
        Response.temporaryRedirect("/echo")
      case "/loop" =>
        Response.redirect("/loop")
      case p if p.endsWith("/whoAmI") =>
        Response.redirect("/echo")
      case "/cross" =>
        Response.redirect(s"http://127.0.0.1:${port}/echo")
      case _ =>
        echo

  protected def withServer[A](body: String => Rx[A]): Rx[A] =
    var port = 0
    Http
      .server
      .withPort(0)
      .withHandler(handle(port))
      .startAndAwait { server =>
        port = server.localPort
        body(s"http://localhost:${port}")
      }

  private def client(base: String) = Http.client.noRetry.withBaseUri(base).newAsyncClient

  test("follow a redirect") {
    withServer { base =>
      client(base)
        .send(Request.get("/found"))
        .map { r =>
          r.statusCode shouldBe 200
          r.contentAsString shouldBe Some("GET|/echo||-|-")
        }
    }
  }

  test("resolve a relative location against the request URI") {
    withServer { base =>
      client(base)
        .send(Request.get("/dir/relative"))
        .map(_.contentAsString shouldBe Some("GET|/dir/echo?q=1||-|-"))
    }
  }

  test("turn a POST or PUT into a GET on 303 and keep a POST on 307") {
    withServer { base =>
      val http = client(base)
      http
        .send(Request.post("/see-other").withTextContent("body"))
        .flatMap { r =>
          r.contentAsString shouldBe Some("GET|/echo||-|-")
          http.send(Request.post("/temporary").withTextContent("body"))
        }
        .flatMap { r =>
          r.contentAsString shouldBe Some("POST|/echo|body|-|-")
          http.send(Request.put("/see-other").withTextContent("body"))
        }
        .map(_.contentAsString shouldBe Some("GET|/echo||-|-"))
    }
  }

  test("return the redirect with noFollowRedirects") {
    withServer { base =>
      Http
        .client
        .noRetry
        .noFollowRedirects
        .withBaseUri(base)
        .newAsyncClient
        .send(Request.get("/found"))
        .map { r =>
          r.status shouldBe HttpStatus.Found_302
          r.location shouldBe Some("/echo")
        }
    }
  }

  test("fail after maxRedirects") {
    withServer { base =>
      Http
        .client
        .noRetry
        .withMaxRedirects(3)
        .withBaseUri(base)
        .newAsyncClient
        .send(Request.get("/loop"))
        .map(_ => fail("expected too many redirects"))
        .recover { case e: HttpException =>
          e.errorCode shouldBe HttpErrorCode.TooManyRedirects
        }
    }
  }

  test("an RPC call fails on a redirect it does not follow") {
    withServer { base =>
      val http = Http.client.noRetry.noFollowRedirects.withBaseUri(base).newAsyncClient
      RPCClient
        .of[IdentityApi]
        .newAsyncClient(http)
        .call[String]("whoAmI")
        .map(_ => fail("expected an HttpException"))
        .recover { case e: HttpException =>
          e.statusCode shouldBe Some(302)
        }
    }
  }

  test("send no credential across origins") {
    // localhost and 127.0.0.1 are different origins
    withServer { base =>
      val store = OAuthClient("my-app", s"${base}/token").tokenStore
      store.save(OAuthTokens("t1"))
      val http = Http.client.noRetry.withAsyncRequestFilter(store.bearerFilter(base)).newAsyncClient
      http
        .send(Request.get(s"${base}/found"))
        .flatMap { r =>
          r.contentAsString shouldBe Some("GET|/echo||Bearer t1|-")
          http.send(
            Request
              .get(s"${base}/cross")
              .withAuthorization("Basic secret")
              .addHeader(HttpHeader.Cookie, "c=1")
          )
        }
        .map(_.contentAsString shouldBe Some("GET|/echo||-|-"))
    }
  }

end HttpRedirectSuite
