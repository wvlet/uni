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

import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.scalajs.js

/**
  * Redirects in a browser, where `fetch` follows them, against the `BrowserTestServer` of the
  * build.
  */
class BrowserRedirectTest extends UniTest:

  // localhost and 127.0.0.1 are different origins
  private val base = s"http://localhost:${js.Dynamic.global.uniTestHttpPort}"

  private val config = Http.client.noRetry.withBaseUri(base)
  private val client = config.newAsyncClient

  private def failureOf(client: HttpAsyncClient, request: Request): Rx[HttpException] = client
    .send(request)
    .transform(_.failed.get)
    .map {
      case e: HttpException =>
        e
      case e =>
        fail(s"unexpected ${e}")
    }

  test("follow a redirect") {
    client
      .send(Request.get("/found"))
      .map { r =>
        r.statusCode shouldBe 200
        r.contentAsString shouldBe Some("GET|/echo||-")
      }
  }

  test("turn a POST into a GET on 302 and 303 and keep it on 307") {
    def post(path: String) = client
      .send(Request.post(path).withTextContent("body"))
      .map(_.contentAsString.getOrElse(""))
    for
      found     <- post("/found")
      seeOther  <- post("/see-other")
      temporary <- post("/temporary")
    yield
      found shouldBe "GET|/echo||-"
      seeOther shouldBe "GET|/echo||-"
      temporary shouldBe "POST|/echo|body|-"
  }

  test("drop Authorization only when a redirect leaves the origin") {
    def get(path: String) = client
      .send(Request.get(path).withAuthorization("Bearer t1"))
      .map(_.contentAsString.getOrElse(""))
    for
      same  <- get("/found")
      cross <- get("/cross")
    yield
      same shouldBe "GET|/echo||Bearer t1"
      cross shouldBe "GET|/echo||-"
  }

  test("follow no redirect of a request with an API key") {
    def check(name: String): Rx[Unit] =
      def get(path: String)    = Request.get(path).addHeader(name, "k1")
      def verify(e: Throwable) =
        e shouldMatch { case e: HttpException =>
          e.errorCode shouldBe HttpErrorCode.UnexpectedResponse
          e.isRetryable shouldBe false
          e.getMessage shouldContain name
        }
      for
        direct <- client.send(get("/echo"))
        // The page can't tell a redirect within the origin from one that leaves it
        same   <- failureOf(client, get("/found"))
        cross  <- failureOf(client, get("/cross"))
        limit  <- failureOf(config.withMaxRedirects(20).newAsyncClient, get("/cross"))
        stream <- client.sendStreaming(get("/cross")).transform(_.failed.get)
        head   <- client.sendStreaming(get("/cross"), _ => ()).transform(_.failed.get)
        sse    <- client.sendSSE(get("/cross")).transform(_.failed.get)
      yield
        direct.statusCode shouldBe 200
        Seq(same, cross, limit, stream, head, sse).foreach(verify)

    for
      _ <- check("x-api-key")
      _ <- check("x-goog-api-key")
      _ <- check("x-amz-security-token")
    yield ()
  }

  test("follow a redirect of a streamed request") {
    client
      .sendStreaming(Request.get("/found"))
      .map(chunk => String(chunk, "UTF-8") shouldBe "GET|/echo||-")
  }

  test("noFollowRedirects fails and says why") {
    failureOf(config.noFollowRedirects.newAsyncClient, Request.get("/found")).map { e =>
      e.errorCode shouldBe HttpErrorCode.UnexpectedResponse
      e.isRetryable shouldBe false
      e.getMessage shouldContain "does not follow redirects"
    }
  }

  test("follow none with a limit under the browser's") {
    // 10 is the default elsewhere, but here the caller asked for it
    for
      e <- failureOf(config.withMaxRedirects(10).newAsyncClient, Request.get("/found"))
      r <- config.withMaxRedirects(20).newAsyncClient.send(Request.get("/found"))
    yield
      e.getMessage shouldContain "noMaxRedirects"
      r.statusCode shouldBe 200
  }

  test("a redirect loop ends") {
    client.send(Request.get("/loop")).transform(_.isFailure).map(_ shouldBe true)
  }

end BrowserRedirectTest
