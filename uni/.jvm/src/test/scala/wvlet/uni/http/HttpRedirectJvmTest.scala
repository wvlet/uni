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

class HttpRedirectJvmTest extends HttpRedirectSuite:

  test("the sync client follows a redirect") {
    withServer { base =>
      val http = Http.client.noRetry.withBaseUri(base).newSyncClient
      try
        http.send(Request.post("/see-other").withTextContent("body")).contentAsString shouldBe
          Some("GET|/echo||-|-")
      finally http.close()
      Rx.single(())
    }
  }
