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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.test.UniTest

class RxComputedThreadTest extends UniTest:

  /** Run the bodies on their own threads, and fail if they don't finish */
  private def race(bodies: (() => Unit)*): Unit =
    val done   = CountDownLatch(bodies.size)
    val failed = AtomicReference[Throwable](null)
    bodies.foreach { b =>
      val t = Thread(() =>
        try
          b()
        catch
          case e: Throwable =>
            failed.set(e)
        finally
          done.countDown()
      )
      t.setDaemon(true)
      t.start()
    }
    done.await(60, TimeUnit.SECONDS) shouldBe true
    failed.get() shouldBe null

  test("two writers leave every subscriber with the last value, without overlapping calls") {
    for round <- 0 until 200 do
      val a       = Rx.variable(0)
      val b       = Rx.variable(0)
      val c       = Rx.computed(a, b)(_ -> _)
      val active  = AtomicInteger(0)
      val overlap = AtomicInteger(0)
      @volatile
      var last: Any = null
      c.runContinuously { v =>
        if active.incrementAndGet() != 1 then
          overlap.incrementAndGet()
        last = v
        active.decrementAndGet()
      }
      race(
        () => (1 to 50).foreach(i => a := i),
        () =>
          (1 to 50).foreach { i =>
            b := i
          }
      )
      c.get shouldBe (50, 50)
      last shouldBe (50, 50)
      overlap.get() shouldBe 0
  }

  test("subscribing and cancelling while another thread writes doesn't deadlock") {
    val a = Rx.variable(0)
    val b = Rx.variable(0)
    val c = Rx.computed(a, b)(_ + _)
    val d = Rx.computed(c, a)(_ + _)
    race(
      () => (1 to 3000).foreach(i => a := i),
      () => (1 to 3000).foreach(i => b := i),
      () => (1 to 3000).foreach(_ => d.runContinuously(_ => ()).cancel),
      () => (1 to 3000).foreach(_ => c.runContinuously(_ => ()).cancel)
    )
    d.get shouldBe 9000
  }

  test("misuse on one thread doesn't drop another thread's delivery") {
    for _ <- 0 until 500 do
      val a   = Rx.variable(0)
      val b   = Rx.variable(0)
      val bad =
        Rx.computed(a, b)((x, y) =>
          if x == 1 && y == 0 then
            Rx.variable(0).get
          else
            x + y
        )
      @volatile
      var last = -1
      bad.runContinuously(last = _)
      race(
        () =>
          try
            a := 1
          catch
            case _: RxStateException =>
        ,
        () =>
          try
            b := 5
          catch
            case _: RxStateException =>
      )
      last shouldBe 6
  }

  test("a subscriber that joins during a write ends on the last value") {
    for i <- 0 until 500 do
      val a = Rx.variable(0)
      val c = Rx.computed(a)(identity)
      @volatile
      var last = -1
      race(() => a := 1, () => c.runContinuously(last = _))
      last shouldBe 1
  }

  test("a computed created during a write doesn't keep the old value") {
    // Both threads spin until the other is in the same round, so the write meets the creation
    val rounds = 20000
    val vars   = Vector.fill(rounds)(Rx.variable(0))
    val values = Array.fill(rounds)(-1)
    val here   = AtomicInteger(0)
    val there  = AtomicInteger(0)

    // Before the timeout of race, so a thread left alone stops spinning
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50)

    def meet(round: Int, mine: AtomicInteger, other: AtomicInteger): Unit =
      mine.set(round + 1)
      var spins = 0
      while other.get() <= round do
        spins += 1
        if spins < 10000 then
          Thread.onSpinWait()
        else
          // The threads may share a core
          Thread.`yield`()
          if System.nanoTime() > deadline then
            throw IllegalStateException(s"the other thread didn't reach round ${round}")

    race(
      () =>
        vars
          .indices
          .foreach { i =>
            meet(2 * i, here, there)
            vars(i) := 1
            meet(2 * i + 1, here, there)
          },
      () =>
        vars
          .indices
          .foreach { i =>
            meet(2 * i, there, here)
            val c = Rx.computed(vars(i))(identity)
            c.get
            meet(2 * i + 1, there, here)
            // No other write advances the epoch before this read
            values(i) = c.get
          }
    )
    values.count(_ != 1) shouldBe 0
  }

end RxComputedThreadTest
