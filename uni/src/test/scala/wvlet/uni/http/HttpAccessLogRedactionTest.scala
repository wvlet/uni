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

import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

class HttpAccessLogRedactionTest extends UniTest:

  test("redact every credential header by default") {
    val credentials = Seq(
      "Authorization",
      "Proxy-Authorization",
      "Cookie",
      "X-Api-Key",
      "x-goog-api-key",
      "X-Amz-Security-Token"
    )
    val request =
      credentials.foldLeft(Request.get("/a").addHeader("Accept", "text/plain")) { (r, name) =>
        r.addHeader(name, "s3cret")
      }
    val writer = HttpAccessLogWriter.inMemory()
    HttpAccessLogFilter(writer)
      .apply(request, _ => Rx.single(Response.ok.addHeader("Set-Cookie", "s3cret")))
      .map { _ =>
        val entry = writer.entries.head
        entry("request_header") shouldBe
          (credentials.map(_.toLowerCase -> "[redacted]").toMap + ("accept" -> "text/plain"))
        entry("response_header") shouldBe Map("set-cookie" -> "[redacted]")
      }
  }

end HttpAccessLogRedactionTest
