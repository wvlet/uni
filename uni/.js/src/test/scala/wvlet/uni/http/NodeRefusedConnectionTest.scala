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

class NodeRefusedConnectionTest extends UniTest:

  private val request = Request.get("/secret-path?sig=secret-sig")

  /** Calls `body` with the port of a server that has stopped */
  private def withClosedPort[A](body: Int => Rx[A]): Rx[A] = NodeServerConfig()
    .withHandler(_ => Response.ok)
    .withPort(0)
    .startAndAwait(server => Rx.single(server.localPort))
    .flatMap(body)

  private def failure(rx: Rx[?]): Rx[Option[Throwable]] = rx
    .map(_ => None)
    .recover { case e: Throwable =>
      Some(e)
    }

  private def check(e: Option[Throwable], port: Int): Unit =
    e shouldMatch { case Some(e: HttpException) =>
      e.errorCode shouldBe HttpErrorCode.ConnectionFailed
      e.getMessage shouldBe
        s"Request to 127.0.0.1:${port} failed: fetch failed (connect ECONNREFUSED 127.0.0.1:${port})"
    }

  private def client(port: Int): HttpAsyncClient =
    Http.client.withBaseUri(s"http://127.0.0.1:${port}").newAsyncClient

  private def checkAsync(call: HttpAsyncClient => Rx[?]): Rx[Unit] = withClosedPort { port =>
    failure(call(client(port))).map { e =>
      check(e, port)
      e.get.getCause shouldMatch { case _: js.JavaScriptException =>
      }
    }
  }

  test("async send names the host and port") {
    checkAsync(_.send(request))
  }

  test("sendStreaming names the host and port") {
    checkAsync(_.sendStreaming(request))
  }

  test("sendStreaming with onResponse names the host and port") {
    checkAsync(_.sendStreaming(request, _ => ()))
  }

  test("sendSSE names the host and port") {
    checkAsync(_.sendSSE(request))
  }

  test("sync send names the host and port") {
    withClosedPort { port =>
      // The sync client blocks the event loop, so first see that the server's port has closed
      failure(client(port).send(request)).map { e =>
        check(e, port)
        val syncClient =
          Http
            .client
            .withBaseUri(s"http://127.0.0.1:${port}")
            .withReadTimeoutMillis(5000)
            .newSyncClient
        check(Some(intercept[HttpException](syncClient.send(request))), port)
      }
    }
  }

  test("sync send doesn't quote the URL of an invalid request") {
    val client = Http.client.newSyncClient
    val e      = intercept[HttpException](
      client.send(Request.get("http://user:secret@127.0.0.1:81/secret-path"))
    )
    e.getMessage shouldBe "Request to 127.0.0.1:81 failed: invalid request (TypeError)"
    // No base URI
    intercept[HttpException](client.send(request)).getMessage shouldBe "invalid request (TypeError)"
  }

  test("an invalid request keeps its own error") {
    // fetch refuses a URL with a password
    val invalid = Request.get("http://user:secret@127.0.0.1:81/")
    failure(Http.client.newAsyncClient.send(invalid)).map { e =>
      e shouldMatch { case Some(_: js.JavaScriptException) =>
      }
    }
  }

end NodeRefusedConnectionTest
