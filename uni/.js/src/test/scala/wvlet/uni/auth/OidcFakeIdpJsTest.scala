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
package wvlet.uni.auth

import wvlet.uni.http.Http
import wvlet.uni.http.Request
import wvlet.uni.rx.Rx

class OidcFakeIdpJsTest extends OidcFakeIdpSuite:

  test("the sync client refuses an async request filter on Scala.js") {
    val http = Http.client.withAsyncRequestFilter(req => Rx.single(req)).newSyncClient
    try intercept[UnsupportedOperationException] {
        http.send(Request.get("http://localhost:9/echo"))
      }
    finally http.close()
  }
