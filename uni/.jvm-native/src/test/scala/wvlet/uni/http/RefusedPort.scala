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

import java.net.{InetAddress, ServerSocket, Socket}

/**
  * A port of 127.0.0.1 that refuses connections until this is closed. It is the local port of a
  * connected client, so no server of another test can get it. A port that is only bound doesn't
  * work: on macOS, connecting to it times out.
  */
class RefusedPort extends AutoCloseable:
  private val loopback = InetAddress.getByName("127.0.0.1")
  private val listener = ServerSocket(0, 1, loopback)
  private val client   = Socket(loopback, listener.getLocalPort)

  val port: Int = client.getLocalPort

  override def close(): Unit =
    try client.close()
    finally listener.close()

end RefusedPort
