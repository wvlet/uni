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
package wvlet.uni.ai.mcp

import wvlet.uni.http.{HttpMethod, Request, RequestAttribute, RequestAttributes}
import wvlet.uni.test.UniTest

object McpCaller:
  val Name: RequestAttribute[String] = RequestAttribute("caller")

trait WhoAmITools:
  def whoAmI(attrs: RequestAttributes, prefix: String): String

class WhoAmIToolsImpl extends WhoAmITools:
  def whoAmI(attrs: RequestAttributes, prefix: String): String =
    s"${prefix}${attrs.get(McpCaller.Name).getOrElse("anonymous")}"

class MCPRequestAttributesTest extends UniTest:
  private val server = MCPServer().withTools[WhoAmITools](WhoAmIToolsImpl())

  private val toolCall =
    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"whoAmI","arguments":{"prefix":"user:","attrs":{}}}}"""

  test("leave RequestAttributes parameters out of the tool schema") {
    val schema = server.tools.find(_.name == "whoAmI").get.inputSchema.toJSON
    schema shouldContain "prefix"
    schema shouldNotContain "attrs"
  }

  test("pass the HTTP request's attributes to tools") {
    server
      .httpHandler
      .handle(
        Request(HttpMethod.POST, "/mcp")
          .withJsonContent(toolCall)
          .withAttribute(McpCaller.Name, "alice")
      )
      .map { response =>
        response.contentAsString.get shouldContain "\"text\":\"user:alice\""
      }
  }

  test("give tools empty attributes without an HTTP request") {
    server
      .handleMessage(toolCall)
      .map { line =>
        line.get shouldContain "\"text\":\"user:anonymous\""
      }
  }

end MCPRequestAttributesTest
