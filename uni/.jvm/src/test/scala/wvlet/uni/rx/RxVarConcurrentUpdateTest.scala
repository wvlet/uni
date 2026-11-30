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
package wvlet.uni.rx

import wvlet.uni.test.UniTest

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class RxVarConcurrentUpdateTest extends UniTest:

  private def startThread(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private def join(t: Thread): Unit =
    t.join(TimeUnit.SECONDS.toMillis(30))
    t.isAlive shouldBe false

  test("keep an update made while another thread is computing its new value") {
    val v           = Rx.variable(0)
    val computing   = CountDownLatch(1)
    val otherFinish = CountDownLatch(1)

    val first = startThread {
      v.update { x =>
        computing.countDown()
        // The other update has to wait for this one, so this normally times out
        otherFinish.await(200, TimeUnit.MILLISECONDS)
        x + 1
      }
    }
    computing.await(30, TimeUnit.SECONDS) shouldBe true
    val second = startThread {
      v.update(_ + 2)
      otherFinish.countDown()
    }
    join(first)
    join(second)
    v.get shouldBe 3
  }

  test("deliver updates from several threads in the order they were made") {
    val updates  = 100000
    val v        = Rx.variable(0)
    var previous = 0
    var skipped  = 0
    v.foreach { x =>
      if x != 0 && x != previous + 1 then
        skipped += 1
      previous = x
    }
    val start   = CyclicBarrier(2)
    val threads = (1 to 2).map { _ =>
      startThread {
        start.await()
        for _ <- 1 to updates do
          v.update(_ + 1)
      }
    }
    threads.foreach(join)
    v.get shouldBe 2 * updates
    skipped shouldBe 0
    previous shouldBe 2 * updates
  }

end RxVarConcurrentUpdateTest
