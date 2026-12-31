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

class NativeRefusedConnectionTest extends UniTest:

  private val refused = RefusedPort()
  private val port    = refused.port

  override protected def afterAll: Unit = refused.close()

  private val config  = Http.client.withBaseUri(s"http://127.0.0.1:${port}")
  private val request = Request.get("/secret-path?sig=secret-sig")

  private def check(body: => Any): Unit =
    val e = intercept[HttpException](body)
    e.errorCode shouldBe HttpErrorCode.ConnectionFailed
    e.getMessage shouldContain s"Failed to connect to 127.0.0.1:${port}: "
    e.getMessage.contains("secret") shouldBe false

  test("sync send names the host and port") {
    check(config.newSyncClient.send(request))
  }

  test("async calls name the host and port") {
    val client = config.newAsyncClient
    check(client.send(request).await)
    check(client.sendStreaming(request).await)
    check(client.sendStreaming(request, _ => ()).await)
    check(client.sendSSE(request).await)
  }

end NativeRefusedConnectionTest
