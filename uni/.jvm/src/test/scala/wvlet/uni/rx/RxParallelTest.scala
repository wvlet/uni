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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
  * Parallelism bounds of parFlatMap and parMapN, which need threads to observe.
  */
class RxParallelTest extends UniTest:

  // Runs `body` while counting how many calls overlap. The first `meeting` calls wait for each other
  private class Overlap(meeting: Int = 1):
    private val met             = CountDownLatch(meeting)
    private val active          = AtomicInteger(0)
    val max                     = AtomicInteger(0)
    def apply[A](body: => A): A =
      val n = active.incrementAndGet()
      max.accumulateAndGet(n, math.max)
      try
        met.countDown()
        met.await(10, TimeUnit.SECONDS)
        // Let a call over the limit overlap, too
        Thread.sleep(20)
        body
      finally
        active.decrementAndGet()

  end Overlap

  private def awaitPending(time: ManualTimeProvider, tasks: Int): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while time.pendingTasks != tasks && System.nanoTime() < deadline do
      Thread.sleep(1)
    time.pendingTasks shouldBe tasks

  test("parFlatMap subscribes at most `parallelism` nested streams at a time") {
    val overlap = Overlap(meeting = 2)
    // lastOption emits after completion, so await waits for every nested stream
    val all =
      Rx.fromSeq(1 to 12)
        .parFlatMap(3)(i => Rx.single(overlap(i)).evalOnBlocking)
        .lastOption
        .toRx
        .await
    all.isDefined shouldBe true
    (overlap.max.get <= 3) shouldBe true
    (overlap.max.get >= 2) shouldBe true
  }

  test("parMapN runs the function in parallel") {
    // The default scheduler has one thread per CPU
    val expected = math.min(2, RxScheduler.default.parallelism)
    val overlap  = Overlap(meeting = expected)
    val seen     = java.util.concurrent.ConcurrentLinkedQueue[Int]()
    Rx.fromSeq(1 to 8).parMapN(4)(i => overlap(i * 2)).tap(seen.add).lastOption.toRx.await
    seen.size shouldBe 8
    (overlap.max.get <= 4) shouldBe true
    (overlap.max.get >= expected) shouldBe true
  }

  test("parFlatMap drains a long queue of synchronous nested streams without deep recursion") {
    // The first nested stream is asynchronous, so the remaining values queue up behind it
    Rx.fromSeq(1 to 100000)
      .parFlatMap(1)(i =>
        if i == 1 then
          Rx.single(i).evalOnBlocking
        else
          Rx.single(i)
      )
      .lastOption
      .toRx
      .await shouldBe Some(100000)
  }

  test("parSequenceN runs at most `parallelism` computations at a time") {
    val overlap = Overlap()
    RxParallel.parSequenceN(2)((1 to 8).map(i => Rx.single(overlap(i)))).await shouldBe (1 to 8)
    (overlap.max.get <= 2) shouldBe true
  }

  test("race cancels the slower computation") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val slowFinished               = AtomicInteger(0)
    val fast                       = RxDeferred[Int]()
    val winners                    = LinkedBlockingQueue[Int]()
    RxParallel
      .race(
        fast.get,
        Rx.delay(300, TimeUnit.MILLISECONDS)
          .map { _ =>
            slowFinished.incrementAndGet()
            2
          }
      )
      .run(winners.add)
    awaitPending(time, 1)
    fast.complete(1).run()
    winners.poll(10, TimeUnit.SECONDS) shouldBe 1
    awaitPending(time, 0)
    time.advance(300)
    slowFinished.get shouldBe 0
  }

  test("parSequence cancels running computations after the first error") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val finished                   = AtomicInteger(0)
    val failures                   = LinkedBlockingQueue[Throwable]()
    RxRunner.run(
      RxParallel.parSequence(
        Seq(
          Rx.delay(50, TimeUnit.MILLISECONDS)
            .flatMap(_ => Rx.exception[Int](IllegalStateException("bad"))),
          Rx.delay(300, TimeUnit.MILLISECONDS)
            .map { _ =>
              finished.incrementAndGet()
              2
            }
        )
      )
    ) {
      case OnFailure(e) =>
        failures.add(e)
      case _ =>
    }
    awaitPending(time, 2)
    time.advance(50)
    failures.poll(10, TimeUnit.SECONDS) shouldMatch { case _: IllegalStateException =>
    }
    awaitPending(time, 0)
    time.advance(300)
    finished.get shouldBe 0
  }

  test("cancelling a race subscription cancels every computation") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val finished                   = AtomicInteger(0)
    def slow(v: Int): Rx[Int]      = Rx
      .delay(300, TimeUnit.MILLISECONDS)
      .map { _ =>
        finished.incrementAndGet()
        v
      }
    val c = RxParallel.race(slow(1), slow(2)).run()
    awaitPending(time, 2)
    c.cancel
    awaitPending(time, 0)
    time.advance(300)
    finished.get shouldBe 0
  }

  test("Rx.parallel runs RxParallel operations") {
    Rx.parallel.parTraverseN(2)(1 to 4)(i => Rx.single(i * 10)).await shouldBe Seq(10, 20, 30, 40)
  }

end RxParallelTest
