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

import wvlet.uni.test.UniTest

import java.net.ConnectException
import java.net.http.HttpConnectTimeoutException

class HttpRefusedConnectionTest extends UniTest:

  private val refused = RefusedPort()
  private val port    = refused.port

  override protected def afterAll: Unit = refused.close()

  private val config: HttpClientConfig = Http.client.withBaseUri(s"http://127.0.0.1:${port}")
  private val request                  = Request.get("/secret-path?sig=secret-sig")
  private val message                  = s"Failed to connect to 127.0.0.1:${port}"

  private def checkRetried(e: HttpMaxRetryException): Unit =
    e.getCause shouldMatch { case c: ConnectException =>
      c.getMessage shouldBe message
      // The JDK's own error
      c.getCause shouldMatch { case _: ConnectException =>
      }
    }
    e.getMessage shouldContain s": ${message}"
    e.getMessage.contains("secret") shouldBe false
    e.response.contentAsString shouldBe Some(message)

  test("sync send names the host and port") {
    val client = config.noRetry.newSyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(request)))
  }

  test("sync send names the host and port after a retry") {
    val client = config.withMaxRetry(2).newSyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(request)))
  }

  test("async send names the host and port") {
    val client = config.withMaxRetry(2).newAsyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(request).await))
  }

  test("streaming calls name the host and port") {
    val client                    = config.newAsyncClient
    def check(body: => Any): Unit = intercept[ConnectException](body).getMessage shouldBe message
    check(client.sendStreaming(request).await)
    check(client.sendStreaming(request, _ => ()).await)
    check(client.sendSSE(request).await)
  }

  private def named(e: Throwable): Throwable = JavaHttpChannelHelper.nameTarget(
    Request.get("https://user:secret@example.com/path?sig=secret"),
    e
  )

  test("say that the host name could not be resolved") {
    val e = ConnectException()
    e.initCause(java.nio.channels.UnresolvedAddressException())
    named(e).getMessage shouldBe
      "Failed to connect to example.com:443: the host name could not be resolved"
  }

  test("a connect timeout names the host and port, and is still retried") {
    val jdkError = HttpConnectTimeoutException("HTTP connect timed out")
    jdkError.initCause(ConnectException("HTTP connect timed out"))
    val expected = "Failed to connect to example.com:443: HTTP connect timed out"
    val e        = named(jdkError)
    e shouldMatch { case _: HttpConnectTimeoutException =>
    }
    e.getMessage shouldBe expected
    val failed = HttpExceptionClassifier.classifyExecutionFailure(e)
    failed.isRetryable shouldBe true
    failed.cause.getMessage shouldBe expected
  }

  test("limit the time to connect by the connect timeout") {
    // An address of TEST-NET-1, which no host has. Some networks refuse it at once instead of
    // dropping the packets, and then there is no timeout to see
    val config = Http.client.noRetry.withConnectTimeoutMillis(200).withReadTimeoutMillis(20000)
    val start  = System.nanoTime()
    intercept[Exception](config.newSyncClient.send(Request.get("http://192.0.2.1:81/")))
    intercept[Exception](config.newAsyncClient.send(Request.get("http://192.0.2.1:81/")).await)
    ((System.nanoTime() - start) / 1000000 < 10000) shouldBe true
  }

  test("each connect timeout has its own JDK client") {
    val clients = JavaHttpClients()
    val short   = clients.get(Http.client.withConnectTimeoutMillis(200))
    short.connectTimeout().get().toMillis shouldBe 200
    clients.get(Http.client.withConnectTimeoutMillis(0)).connectTimeout().isPresent shouldBe false
    (clients.get(Http.client.withConnectTimeoutMillis(200)) eq short) shouldBe true
  }

  test("leave other errors as they are") {
    val e = java.io.IOException("closed")
    (named(e) eq e) shouldBe true
    val wrapped = java.util.concurrent.CompletionException(e)
    (named(wrapped) eq wrapped) shouldBe true
  }

end HttpRefusedConnectionTest
