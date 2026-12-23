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

/** Readable rejections and the relay on the built-in JVM server, with the JDK client. */
class JvmWebSocketRelayTest extends WebSocketRelaySpec:
  override protected def startServer(
      routes: Seq[WebSocketRoute],
      filters: Seq[RxHttpFilter] = Nil
  ): HttpServer =
    val server = routes
      .foldLeft(Http.server.withPort(0).withFilters(filters))(_.withWebSocketRoute(_))
      .start()
    server shouldMatch { case _: JvmHttpServer =>
    }
    server
