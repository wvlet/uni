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

import wvlet.uni.test.*

import java.util.concurrent.TimeUnit
import scala.collection.mutable.ListBuffer

/** Everything completes on the test thread, so these run on every platform. */
class RxSemaphoreTest extends UniTest:

  private def collect[A](rx: Rx[A]): (ListBuffer[RxEvent], Cancelable) =
    val events = ListBuffer.empty[RxEvent]
    val c      = RxRunner.run(rx)(ev => events += ev)
    (events, c)

  private def available(sem: RxSemaphore): Long =
    var n = -1L
    sem.available.run(n = _)
    n

  test("withPermit releases on cancel") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val sem                        = RxSemaphore(1)
    val (events, c)                = collect(sem.withPermit(Rx.timer(1, TimeUnit.HOURS)))
    available(sem) shouldBe 0
    c.cancel
    available(sem) shouldBe 1
    c.cancel
    available(sem) shouldBe 1
    events shouldBe empty
  }

  test("withPermit releases after an empty stream") {
    val sem         = RxSemaphore(1)
    val (events, _) = collect(sem.withPermit(Rx.empty[Int]))
    events.toSeq shouldBe Seq(OnCompletion)
    available(sem) shouldBe 1
  }

  test("withPermit holds the permit until the last of several values") {
    val sem         = RxSemaphore(1)
    val during      = ListBuffer.empty[Long]
    val (events, _) = collect(sem.withPermit(Rx.fromSeq(1 to 3)).tap(_ => during += available(sem)))
    events.toSeq shouldBe Seq(OnNext(1), OnNext(2), OnNext(3), OnCompletion)
    during.toSeq shouldBe Seq(0L, 0L, 0L)
    available(sem) shouldBe 1
  }

  test("withPermit releases before it reports a failure") {
    val sem   = RxSemaphore(1)
    val error = IllegalStateException("boom")
    var seen  = -1L
    RxRunner.run(sem.withPermit(Rx.exception[Int](error))) {
      case OnFailure(e) =>
        (e eq error) shouldBe true
        seen = available(sem)
      case other =>
        fail(s"Unexpected event: ${other}")
    }
    seen shouldBe 1
    available(sem) shouldBe 1
  }

  test("withPermit goes on past an error that does not end the stream") {
    val sem    = RxSemaphore(1)
    val events = ListBuffer.empty[RxEvent]
    val error  = IllegalStateException("odd")
    RxRunner.runContinuously(
      sem.withPermit(
        Rx.fromSeq(1 to 3)
          .map { i =>
            if i == 2 then
              throw error
            i
          }
      )
    )(events += _)
    events.toSeq shouldBe Seq(OnNext(1), OnError(error), OnNext(3), OnCompletion)
    available(sem) shouldBe 1
  }

  test("withPermit releases when the subscriber wants no more values") {
    val sem    = RxSemaphore(1)
    val source = Rx.variable(1)
    collect(sem.withPermit(source).take(1))._1.toSeq shouldBe Seq(OnNext(1), OnCompletion)
    available(sem) shouldBe 1
    RxRunner.runOnce(sem.withPermit(source))(_ => ())
    source := 2
    available(sem) shouldBe 1
  }

  test("withPermitN releases every permit once") {
    val sem = RxSemaphore(3)
    collect(sem.withPermitN(2)(Rx.fromSeq(1 to 3)))
    available(sem) shouldBe 3
  }

  test("cancelling withPermit while it waits for a permit takes none") {
    val sem         = RxSemaphore(0)
    val (events, c) = collect(sem.withPermit(Rx.single(1)))
    c.cancel
    sem.release.run()
    events shouldBe empty
    available(sem) shouldBe 1
  }

  test("the permit goes to the next waiting withPermit") {
    val sem     = RxSemaphore(1)
    val gate    = RxDeferred[Int]()
    val (e1, _) = collect(sem.withPermit(gate.get))
    val (e2, _) = collect(sem.withPermit(Rx.single(2)))
    e2 shouldBe empty
    gate.complete(1).run()
    e1.toSeq shouldBe Seq(OnNext(1), OnCompletion)
    e2.toSeq shouldBe Seq(OnNext(2), OnCompletion)
    available(sem) shouldBe 1
  }

  test("a flatMap after withPermit can take the permit again") {
    val sem         = RxSemaphore(1)
    val (events, _) = collect(
      sem.withPermit(Rx.single(1)).flatMap(i => sem.withPermit(Rx.single(i + 1)))
    )
    events.toSeq shouldBe Seq(OnNext(2), OnCompletion)
    available(sem) shouldBe 1
  }

end RxSemaphoreTest
