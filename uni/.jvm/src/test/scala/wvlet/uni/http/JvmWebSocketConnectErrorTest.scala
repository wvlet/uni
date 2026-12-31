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

import java.net.{ConnectException, InetAddress, ServerSocket}

class JvmWebSocketConnectErrorTest extends UniTest:

  private val refused = RefusedPort()

  override protected def afterAll: Unit = refused.close()

  private val handler = new WebSocketHandler {}

  private def connectTo(uri: String, client: WebSocketClient = Http.webSocketClient): Any =
    client.connect(uri, handler).await

  test("a refused connection names the host and port") {
    val e = intercept[ConnectException](
      connectTo(s"ws://user:secret@127.0.0.1:${refused.port}/secret?token=secret")
    )
    e.getMessage shouldBe s"Failed to connect to 127.0.0.1:${refused.port}"
  }

  test("a connect timeout names the host and port") {
    // Accepts the connection in its backlog and never answers the upgrade
    val silent = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try
      val port = silent.getLocalPort
      val e    = intercept[HttpException](
        connectTo(
          s"ws://127.0.0.1:${port}/secret?token=secret",
          Http.webSocketClient.withConnectTimeoutMillis(300)
        )
      )
      e.errorCode shouldBe HttpErrorCode.ConnectionTimeout
      e.getMessage shouldBe s"WebSocket connect to 127.0.0.1:${port} timed out"
    finally
      silent.close()
  }

  test("an invalid URL fails without quoting it") {
    Seq(
      "ws://127.0.0.1/a?token=secret value" -> "Illegal character in query",
      "http://127.0.0.1/a?token=secret"     -> "the scheme must be ws or wss",
      "/a?token=secret"                     -> "the scheme must be ws or wss",
      "ws:///a?token=secret"                -> "it has no valid host",
      "ws://127.0.0.1/a?token=secret#b"     -> "it must not have a fragment"
    ).foreach { (uri, reason) =>
      val e = intercept[IllegalArgumentException](connectTo(uri))
      e.getMessage shouldContain "Invalid WebSocket URL: "
      e.getMessage shouldContain reason
      e.toString.contains("secret") shouldBe false
      e.getCause shouldBe null
    }
  }

end JvmWebSocketConnectErrorTest
