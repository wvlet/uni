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

import wvlet.uni.test.UniTest

class HttpOriginHostAndPortTest extends UniTest:

  test("hostAndPort keeps only the host and port") {
    HttpOrigin.hostAndPort("http://127.0.0.1:7999/a?sig=x#f") shouldBe Some("127.0.0.1:7999")
    HttpOrigin.hostAndPort("https://user:p@example.com/a@b") shouldBe Some("example.com:443")
    HttpOrigin.hostAndPort("http://[::1]:80?sig=x") shouldBe Some("[::1]:80")
    HttpOrigin.hostAndPort("ws://user:p@example.com/a?token=x") shouldBe Some("example.com:80")
    HttpOrigin.hostAndPort("wss://example.com?token=x") shouldBe Some("example.com:443")
    HttpOrigin.hostAndPort("/a?sig=x") shouldBe None
  }

  test("only http and https have an origin that credentials may go to") {
    HttpOrigin.of("ws://example.com") shouldBe None
    HttpOrigin.of("wss://example.com") shouldBe None
  }

end HttpOriginHostAndPortTest
