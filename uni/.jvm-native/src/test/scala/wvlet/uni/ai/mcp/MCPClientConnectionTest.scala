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

import wvlet.uni.http.RefusedPort
import wvlet.uni.rx.{Rx, RxResource}
import wvlet.uni.test.UniTest

class MCPClientConnectionTest extends UniTest:

  test("a refused connection is an MCPClientException that names the server") {
    RxResource
      .fromAutoCloseable(Rx.single(RefusedPort()))
      .use { refused =>
        MCP
          .client
          .connect(s"http://127.0.0.1:${refused.port}/mcp")
          .map[MCPClientException](_ => throw IllegalStateException("connect should fail"))
          .recover { case e: MCPClientException =>
            e
          }
          .map { e =>
            e.code shouldBe MCPClientException.NoResponse
            e.getMessage shouldContain s"127.0.0.1:${refused.port}"
          }
      }
  }

end MCPClientConnectionTest
