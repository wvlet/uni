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
package wvlet.uni.http.netty

import wvlet.uni.http.{HttpServer, RxHttpHandler, StreamBackpressureSpec}
import wvlet.uni.rx.Rx

import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Backpressure of streamed responses on the Netty server. */
class NettyStreamBackpressureTest extends StreamBackpressureSpec:
  override protected def startServer(handler: RxHttpHandler): HttpServer = NettyServerConfig()
    .withPort(0)
    .withGracefulShutdown(quietPeriodSeconds = 0, timeoutSeconds = 1)
    .withRxHandler(handler)
    .start()

  test("not block a thread that updates an RxVar") {
    val payload = "x" * (16 * 1024)
    val latest  = Rx.variable("start")
    withStream(latest) { server =>
      val socket = openStream(server)
      try
        (socket.getInputStream.read() >= 0) shouldBe true
        val done      = CountDownLatch(1)
        val publisher = Thread { () =>
          (1 to 1000).foreach(i => latest := s"${i} ${payload}")
          done.countDown()
        }
        publisher.setDaemon(true)
        publisher.start()
        done.await(10, TimeUnit.SECONDS) shouldBe true
      finally
        socket.close()
    }
  }

end NettyStreamBackpressureTest
