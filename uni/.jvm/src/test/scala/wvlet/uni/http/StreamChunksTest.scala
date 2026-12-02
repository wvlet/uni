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

import wvlet.uni.rx.OnCompletion
import wvlet.uni.rx.OnFailure
import wvlet.uni.rx.OnNext
import wvlet.uni.rx.RxRunner
import wvlet.uni.test.UniTest

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StreamChunksTest extends UniTest:
  private val body = Array.tabulate[Byte](256 * 1024)(i => (i * 31).toByte)

  // The bytes and the end event of one streamed body
  private def read(open: => InputStream): (Array[Byte], Any) =
    val out  = ByteArrayOutputStream()
    val done = CountDownLatch(1)
    @volatile
    var end: Any = null
    val c        =
      RxRunner.run(JavaHttpChannelHelper.streamChunks(_ => open)) {
        case OnNext(chunk) =>
          val b = chunk.asInstanceOf[Array[Byte]]
          out.write(b, 0, b.length)
        case e @ (OnCompletion | OnFailure(_)) =>
          end = e
          done.countDown()
        case _ =>
      }
    done.await(10, TimeUnit.SECONDS) shouldBe true
    c.cancel
    (out.toByteArray, end)

  test("should deliver every chunk of a body that is read before the subscription starts") {
    // Many streams at once, so that readers often run ahead of their subscribers
    val pool = Executors.newFixedThreadPool(4 * Runtime.getRuntime.availableProcessors)
    try
      val results = (0 until 400).map { _ =>
        pool.submit(() => read(ByteArrayInputStream(body)))
      }
      results.foreach { f =>
        val (bytes, end) = f.get()
        end shouldBe OnCompletion
        java.util.Arrays.equals(bytes, body) shouldBe true
      }
    finally
      pool.shutdown()
  }

  test("should end with the failure of the body") {
    val (_, end) = read(throw IOException("broken"))
    end shouldMatch { case OnFailure(e: IOException) =>
      e.getMessage shouldBe "broken"
    }
  }

  test("should stop reading an endless body that no one reads") {
    val reads   = java.util.concurrent.atomic.AtomicInteger(0)
    val endless =
      new InputStream:
        override def read(): Int                                   = 'a'
        override def read(b: Array[Byte], off: Int, len: Int): Int =
          reads.incrementAndGet()
          java.util.Arrays.fill(b, off, off + len, 'a'.toByte)
          len
    val first = CountDownLatch(1)
    val c     =
      RxRunner.run(JavaHttpChannelHelper.streamChunks(_ => endless).take(1)) {
        case OnNext(_) =>
          first.countDown()
        case _ =>
      }
    try
      first.await(10, TimeUnit.SECONDS) shouldBe true
      Thread.sleep(200)
      (reads.get <= 100) shouldBe true
    finally
      c.cancel
  }

end StreamChunksTest
