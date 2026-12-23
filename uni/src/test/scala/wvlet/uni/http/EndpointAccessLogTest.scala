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

import wvlet.uni.http.router.{Endpoint, Router, RouterHandler}
import wvlet.uni.surface.secret
import wvlet.uni.test.UniTest

object EndpointAccessLogTest:
  case class ChatBody(
      model: String,
      @secret
      prompt: String
  )

  class ChatController:
    @Endpoint(HttpMethod.POST, "/chat/:room")
    def chat(room: String, body: ChatBody): String = s"${room}:${body.model}"

/** The access log of `@Endpoint` calls on each platform's own server. */
class EndpointAccessLogTest extends UniTest:
  import EndpointAccessLogTest.*

  test("record the rpc_* fields of an @Endpoint call") {
    val log = HttpAccessLogWriter.inMemory()
    Http
      .server
      .withPort(0)
      .withFilter(HttpAccessLogFilter(log))
      .withRxHandler(RouterHandler(Router.of[ChatController]))
      .startAndAwait { server =>
        Http
          .client
          .withBaseUri(s"http://localhost:${server.localPort}")
          .newAsyncClient
          .send(Request.post("/chat/r1").withJsonContent("""{"model":"m1","prompt":"hidden"}"""))
          .map { response =>
            response.contentAsString shouldBe Some("r1:m1")
            val entry = log.entries.head
            entry("rpc_interface") shouldBe "wvlet.uni.http.EndpointAccessLogTest.ChatController"
            entry("rpc_class") shouldBe classOf[ChatController].getName
            entry("rpc_method") shouldBe "chat"
            entry("rpc_args") shouldBe Map("room" -> "r1", "body" -> Map("model" -> "m1"))
          }
      }
  }

end EndpointAccessLogTest
