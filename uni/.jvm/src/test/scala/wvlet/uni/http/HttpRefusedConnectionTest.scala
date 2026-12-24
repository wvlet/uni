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
import java.net.InetAddress
import java.net.ServerSocket

class HttpRefusedConnectionTest extends UniTest:

  private def config: HttpClientConfig =
    val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val port   =
      try socket.getLocalPort
      finally socket.close()
    Http.client.withBaseUri(s"http://127.0.0.1:${port}")

  private def checkRetried(e: HttpMaxRetryException): Unit =
    e.getCause shouldMatch { case _: ConnectException =>
    }
    e.getMessage shouldContain "java.net.ConnectException"
    e.response.contentAsString.getOrElse("") shouldContain "java.net.ConnectException"

  test("sync send reports the refused connection") {
    val client = config.noRetry.newSyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(Request.get("/"))))
  }

  test("sync send reports the refused connection after a retry") {
    val client = config.withMaxRetry(2).newSyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(Request.get("/"))))
  }

  test("async send reports the refused connection") {
    val client = config.noRetry.newAsyncClient
    checkRetried(intercept[HttpMaxRetryException](client.send(Request.get("/")).await))
  }

  test("streaming calls raise the connection error") {
    val client = config.newAsyncClient
    intercept[ConnectException](client.sendStreaming(Request.get("/")).await)
    intercept[ConnectException](client.sendStreaming(Request.get("/"), _ => ()).await)
    intercept[ConnectException](client.sendSSE(Request.get("/")).await)
  }

end HttpRefusedConnectionTest
