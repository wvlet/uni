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

import wvlet.uni.http.*
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest

object Caller:
  val Name: RequestAttribute[String] = RequestAttribute("caller")

trait GreetingApi:
  def greet(attrs: RequestAttributes, greeting: String): String
  def whoAmI(attrs: RequestAttributes): String

class GreetingApiImpl extends GreetingApi:
  private def caller(attrs: RequestAttributes): String = attrs
    .get(Caller.Name)
    .getOrElse("anonymous")

  def greet(attrs: RequestAttributes, greeting: String): String = s"${greeting}, ${caller(attrs)}"

  def whoAmI(attrs: RequestAttributes): String = caller(attrs)

trait RawRequestApi:
  def echo(request: Request): String

case class RequestHolder(request: Request)

trait NestedRequestApi:
  def maybe(request: Option[Request]): String
  def held(holder: RequestHolder): String

class RPCRequestAttributesTest extends UniTest:
  private val router = RPCRouter.of[GreetingApi](GreetingApiImpl())
  private val path   = router.findRoute("greet").get.path

  private def dispatch(request: Request) = RPCDispatcher(router).dispatch(request)

  test("bind RequestAttributes from the server-side request") {
    dispatch(
      Request
        .post(path)
        .withJsonContent("""{"request":{"greeting":"Hello"}}""")
        .withAttribute(Caller.Name, "alice")
    ).map { r =>
      r.contentAsString shouldBe Some("\"Hello, alice\"")
    }
  }

  test("ignore body fields that name a RequestAttributes parameter") {
    // An empty object used to decode into the parameter as null
    dispatch(
      Request
        .post(path)
        .withJsonContent(
          """{"request":{"attrs":{},"ATTRS":{"caller":"mallory"},"greeting":"Hi"}}"""
        )
    ).map { r =>
      r.status shouldBe HttpStatus.Ok_200
      r.contentAsString shouldBe Some("\"Hi, anonymous\"")
    }
  }

  test("refuse Request parameters") {
    val e = intercept[IllegalArgumentException] {
      RPCRouter.of[RawRequestApi](
        new RawRequestApi:
          def echo(request: Request): String = request.path
      )
    }
    e.getMessage shouldContain "RequestAttributes"
    intercept[IllegalArgumentException] {
      RPCClient.of[RawRequestApi]
    }
    val nested = intercept[IllegalArgumentException] {
      RPCClient.of[NestedRequestApi]
    }
    nested.getMessage shouldContain "takes a Request in parameter"
    Surface
      .methodsOf[NestedRequestApi]
      .foreach { m =>
        intercept[IllegalArgumentException] {
          MethodCodec(m)
        }
      }
  }

  test("clients send only the wire parameters") {
    val codec = RPCClient.of[GreetingApi].codecs("greet")
    codec.wireParameters.map(_.name) shouldBe Seq("greeting")
    codec.encodeParams(Seq("Hello")).toJSON shouldBe """{"request":{"greeting":"Hello"}}"""
  }

  test("call a method with a RequestAttributes parameter through a client") {
    val http =
      Http.client.withChannelFactory(InMemoryRPCChannelFactory(RPCDispatcher(router))).newSyncClient
    val rpc = RPCClient.of[GreetingApi].newSyncClient(http)
    rpc.call[String]("greet", "Hello") shouldBe "Hello, anonymous"
    rpc.call[String]("whoAmI") shouldBe "anonymous"
  }

  test("refuse a wrong number of client arguments") {
    val codec = RPCClient.of[GreetingApi].codecs("greet")
    val e     = intercept[IllegalArgumentException] {
      codec.encodeParams(Seq(RequestAttributes.empty, "Hello"))
    }
    e.getMessage shouldContain "takes 1 argument(s) (greeting), but got 2"
    intercept[IllegalArgumentException] {
      codec.encodeParams(Seq.empty)
    }
  }

end RPCRequestAttributesTest
