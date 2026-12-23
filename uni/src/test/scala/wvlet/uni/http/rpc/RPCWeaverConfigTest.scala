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
package wvlet.uni.http.rpc

import wvlet.uni.ai.mcp.MCPServer
import wvlet.uni.http.*
import wvlet.uni.http.router.{Endpoint, Router, RouterHandler}
import wvlet.uni.rx.{Rx, RxStream}
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.WeaverConfig

object RPCWeaverConfigTest:
  enum Shape:
    case Circle(radius: Int)
    case Named(name: String, note: Option[String])

  trait ShapeApi:
    def echo(shape: Shape): Shape
    def repeat(shape: Shape, n: Int): RxStream[Shape]
    def bytes(): Array[Byte]

  class ShapeApiImpl extends ShapeApi:
    def echo(shape: Shape): Shape                     = shape
    def repeat(shape: Shape, n: Int): RxStream[Shape] = RxStream(Rx.fromSeq(Seq.fill(n)(shape)))

    def bytes(): Array[Byte] = Array[Byte](1, 2)

  class ShapeController:
    @Endpoint(HttpMethod.POST, "/shape")
    def shape(shape: Shape): Shape = shape

    @Endpoint(HttpMethod.POST, "/shape/:id")
    def fields(id: String, first: Shape, second: Shape): Seq[Shape] = Seq(first, second)

end RPCWeaverConfigTest

class RPCWeaverConfigTest extends UniTest:
  import RPCWeaverConfigTest.*

  private val config = WeaverConfig()
    .withDiscriminatorFieldName("kind")
    .withOmitNoneFields(true)
    .withPackBytesAsBinary(true)

  private val router     = RPCRouter.of[ShapeApi](ShapeApiImpl()).withWeaverConfig(config)
  private val dispatcher = RPCDispatcher(router)

  private def post(handler: RxHttpHandler, path: String, json: String): Response =
    var result = Option.empty[Response]
    handler.handle(Request.post(path).withJsonContent(json)).run(r => result = Some(r))
    result.get

  test("RPCRouter decodes arguments and encodes results with its WeaverConfig") {
    val handler  = RxHttpHandler(dispatcher.dispatch)
    val response = post(
      handler,
      s"/${router.serviceName}/echo",
      """{"request":{"shape":{"kind":"Named","name":"a"}}}"""
    )
    response.contentAsString shouldBe Some("""{"kind":"Named","name":"a"}""")
    // JSON has no binary type, so packBytesAsBinary does not apply
    post(handler, s"/${router.serviceName}/bytes", "{\"request\":{}}").contentAsString shouldBe
      Some("[1,2]")
  }

  test("RPCClient calls a server with the same WeaverConfig") {
    val client = Http.client.withChannelFactory(InMemoryRPCChannelFactory(dispatcher)).newSyncClient
    val rpc    = RPCClient.of[ShapeApi].withWeaverConfig(config).newSyncClient(client)
    rpc.call[Shape]("echo", Shape.Circle(3)) shouldBe Shape.Circle(3)
  }

  test("streamed results follow the WeaverConfig") {
    val client =
      Http.client.withChannelFactory(InMemoryStreamingChannelFactory(dispatcher)).newAsyncClient
    val rpc    = RPCClient.of[ShapeApi].withWeaverConfig(config).newAsyncClient(client)
    val values = Seq.newBuilder[Shape]
    rpc.stream[Shape]("repeat", Shape.Named("a", None), 2).run(values += _)
    values.result() shouldBe Seq.fill(2)(Shape.Named("a", None))
  }

  test("MCP tool schemas name the configured discriminator") {
    val schema = MCPServer().withRouter(router).tools.find(_.name == "echo").get.inputSchema.toJSON
    schema shouldContain "\"kind\""
    schema shouldNotContain "@type"
  }

  test("RouterHandler decodes request bodies with its WeaverConfig") {
    val handler = RouterHandler(Router.of[ShapeController]).withWeaverConfig(config)
    post(handler, "/shape", """{"kind":"Circle","radius":1}""").contentAsString shouldBe
      Some("""{"kind":"Circle","radius":1}""")
    post(
      handler,
      "/shape/x",
      """{"first":{"kind":"Circle","radius":1},"second":{"kind":"Named","name":"b"}}"""
    ).contentAsString shouldBe
      Some("""[{"kind":"Circle","radius":1},{"kind":"Named","name":"b"}]""")
  }

end RPCWeaverConfigTest
