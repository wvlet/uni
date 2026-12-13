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
import wvlet.uni.http.HttpHeader
import wvlet.uni.http.Request
import wvlet.uni.http.Response
import wvlet.uni.rx.Rx

class OidcFakeIdpJvmTest extends OidcFakeIdpSuite:

  test("the sync client waits for an async request filter") {
    Http
      .server
      .withPort(0)
      .withHandler(req =>
        Response.ok.withTextContent(req.header(HttpHeader.Authorization).getOrElse("none"))
      )
      .startAndAwait { server =>
        val base  = s"http://localhost:${server.localPort}"
        val store = OAuthClient("my-app", s"${base}/token").tokenStore
        store.save(OAuthTokens("t1"))
        val http =
          Http.client.noRetry.withAsyncRequestFilter(store.bearerFilter(base)).newSyncClient
        try http.send(Request.get(s"${base}/echo")).contentAsString shouldBe Some("Bearer t1")
        finally http.close()
        Rx.single(())
      }
  }
