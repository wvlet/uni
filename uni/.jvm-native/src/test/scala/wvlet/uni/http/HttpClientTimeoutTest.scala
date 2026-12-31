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

import java.net.{InetAddress, ServerSocket, Socket}
import java.util.concurrent.atomic.AtomicInteger

/** Timeouts and their retries against a server that accepts connections and never answers */
class HttpClientTimeoutTest extends UniTest:

  private class SilentServer extends AutoCloseable:
    private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private var sockets  = List.empty[Socket]
    val connections      = AtomicInteger(0)

    private val acceptor = Thread(() =>
      try
        while true do
          val socket = listener.accept()
          synchronized {
            sockets = socket :: sockets
          }
          connections.incrementAndGet()
      catch
        case _: java.io.IOException =>
          () // Closed
    )

    acceptor.setDaemon(true)
    acceptor.start()

    def uri: String = s"http://127.0.0.1:${listener.getLocalPort}/"

    override def close(): Unit =
      listener.close()
      synchronized(sockets).foreach(_.close())

  end SilentServer

  private val config = Http
    .client
    .withReadTimeoutMillis(300)
    .withRetryContext(
      wvlet.uni.control.Retry.withBackOff(maxRetry = 2, initialIntervalMillis = 1).noRetryLogging
    )

  private def isReadTimeout(e: Throwable, server: SilentServer): Unit =
    e shouldMatch { case h: HttpException =>
      h.errorCode shouldBe HttpErrorCode.ReadTimeout
      h.getMessage shouldContain server.uri.stripPrefix("http://").stripSuffix("/")
    }

  private def check(send: Request => Any): Unit =
    val server = SilentServer()
    try
      val e = intercept[HttpMaxRetryException](send(Request.get(server.uri)))
      isReadTimeout(e.getCause, server)
      server.connections.get() shouldBe 2
      isReadTimeout(intercept[HttpException](send(Request.post(server.uri))), server)
      server.connections.get() shouldBe 3
    finally
      server.close()

  test("the sync client retries a read timeout of a GET, but not of a POST") {
    val client = config.newSyncClient
    try check(client.send)
    finally client.close()
  }

  test("the async client retries a read timeout of a GET, but not of a POST") {
    val client = config.newAsyncClient
    try check(client.send(_).await)
    finally client.close()
  }

end HttpClientTimeoutTest
