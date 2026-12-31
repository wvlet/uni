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

import java.net.{InetAddress, ServerSocket}

class NativeWebSocketConnectErrorTest extends UniTest:

  private val refused = RefusedPort()

  override protected def afterAll: Unit = refused.close()

  private val handler = new WebSocketHandler {}

  private def failure(uri: String, client: WebSocketClient = Http.webSocketClient): HttpException =
    intercept[HttpException](client.connect(uri, handler).await)

  test("a refused connection names the host and port") {
    val e = failure(s"ws://user:secret@127.0.0.1:${refused.port}/secret?token=secret")
    e.errorCode shouldBe HttpErrorCode.ConnectionFailed
    e.getMessage shouldBe s"Failed to connect to 127.0.0.1:${refused.port}"
  }

  test("a connect timeout names the host and port") {
    // Accepts the connection in its backlog and never answers the upgrade
    val silent = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    try
      val port = silent.getLocalPort
      val e    = failure(
        s"ws://127.0.0.1:${port}/secret?token=secret",
        Http.webSocketClient.withConnectTimeoutMillis(300)
      )
      e.errorCode shouldBe HttpErrorCode.ConnectionTimeout
      e.getMessage shouldBe s"WebSocket connect to 127.0.0.1:${port} timed out"
    finally
      silent.close()
  }

  test("an unsupported or invalid URL fails without quoting it") {
    failure("wss://user:secret@127.0.0.1/a?token=secret").getMessage shouldBe
      "The Native client supports only ws:// URLs"
    failure("ws://127.0.0.1:secret/a").getMessage shouldBe
      "Invalid host or port in the WebSocket URL"
  }

end NativeWebSocketConnectErrorTest
