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

import wvlet.uni.http.rpc.RPCRouter
import wvlet.uni.test.UniTest

object HttpServerConfigTest:
  trait GreetApi:
    def greet(name: String): String

  class GreetApiImpl extends GreetApi:
    override def greet(name: String): String = s"Hello, ${name}!"

class HttpServerConfigTest extends UniTest:

  test("shared settings default to the backend's own") {
    val config = Http.server
    config.maxContentLength shouldBe None
    config.withMaxContentLength(1024).maxContentLength shouldBe Some(1024)
    config.withWebSocketPingIntervalMillis(0).webSocketPingIntervalMillis shouldBe Some(0)
  }

  test("withRPCHandler serves the router's methods") {
    import HttpServerConfigTest.*
    val router = RPCRouter.of[GreetApi](GreetApiImpl())
    val config = Http.server.withRPCHandler(router)
    val path   = router.findRoute("greet").get.path
    val call   = Request.post(path).withJsonContent("""{"request":{"name":"uni"}}""")
    config
      .effectiveHandler
      .handle(call)
      .map { response =>
        response.status shouldBe HttpStatus.Ok_200
        response.contentAsString shouldBe Some("\"Hello, uni!\"")
      }
  }

end HttpServerConfigTest
