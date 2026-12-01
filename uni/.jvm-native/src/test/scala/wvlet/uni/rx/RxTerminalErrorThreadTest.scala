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

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*

/**
  * The end of a stream when its events come from several threads. Every wait has a timeout, so a
  * regression fails instead of hanging.
  */
class RxTerminalErrorThreadTest extends UniTest:

  private def await(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private def show(ev: RxEvent): String =
    ev match
      case OnNext(v) =>
        v.toString
      case OnError(e) =>
        s"error ${e.getMessage}"
      case OnFailure(_: Rx.TimeoutException) =>
        "failure timeout"
      case OnFailure(e) =>
        s"failure ${e.getMessage}"
      case OnCompletion =>
        "completion"

  private def bad = IllegalStateException("bad")

  // (operator, the event that ends it while a nested value is being delivered)
  private val ends: Seq[(String, (Rx[Int], Rx[Int]) => Rx[Int])] = Seq(
    "flatMap"     -> ((in, nested) => in.flatMap(_ => nested)),
    "transformRx" -> (
        (in, nested) =>
          in.transformRx[Int] { t =>
            if t.isFailure then
              throw bad
            nested
          }
    ),
    "recoverWith" -> (
        (in, nested) =>
          in.map(_ => throw IllegalArgumentException("skip"))
            .recoverWith { case _: IllegalArgumentException =>
              nested
            }
    )
  )

  for (name, op) <- ends do
    test(s"${name}: a value that another thread is delivering comes before the failure") {
      val input   = RxQueue[Int]()
      val nested  = RxQueue[Int]()
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val seen    = ConcurrentLinkedQueue[String]()
      RxRunner().run(
        op(input, nested).map { x =>
          entered.countDown()
          await(release)
          x
        }
      ) { ev =>
        seen.add(show(ev))
        RxResult.Continue
      }
      input.put(1)
      val t = daemon(nested.put(5))
      await(entered) shouldBe true
      val failing = daemon(input.add(OnFailure(bad)))
      failing.join(10000)
      val blocked = failing.isAlive
      release.countDown()
      t.join(10000)
      blocked shouldBe false
      seen.asScala.toSeq shouldBe Seq("5", "failure bad")
    }

  test("timeout: releases a thread that is blocked while subscribing to the input") {
    given time: ManualTimeProvider              = RxTimeProvider.manual()
    val inputs: Seq[RxBlockingQueue[Int] => Rx[Int]] = Seq(
      q => q,
      _.map(_ + 1),
      q => Rx.single(1).flatMap(_ => q),
      q => q.merge(RxQueue[Int]()),
      _.timeout(1000)
    )
    inputs.foreach { input =>
      val q    = RxBlockingQueue[Int]()
      val seen = ConcurrentLinkedQueue[String]()
      val t    = daemon {
        RxRunner().run(input(q).timeout(100)) { ev =>
          seen.add(show(ev))
          RxResult.Continue
        }
      }
      val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while t.getState != Thread.State.WAITING && System.nanoTime() < waitUntil do
        Thread.sleep(1)
      time.advance(100)
      t.join(5000)
      val released = !t.isAlive
      // Release the thread for the next case even when the timeout did not
      q.put(7)
      t.join(5000)
      seen.asScala.toSeq shouldBe Seq("failure timeout")
      released shouldBe true
    }
  }

end RxTerminalErrorThreadTest
