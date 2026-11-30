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

import scala.collection.mutable.ArrayBuffer

class RxDebounceTest extends UniTest:

  test("emit the last value once the source is quiet") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(0)
    val out                        = ArrayBuffer.empty[Int]
    val c                          = v.debounce(100).subscribe(out += _)
    time.advance(60)
    v := 1
    time.advance(60)
    v := 2
    time.advance(99)
    out.toSeq shouldBe Seq.empty
    time.advance(1)
    out.toSeq shouldBe Seq(2)
    time.advance(1000)
    out.toSeq shouldBe Seq(2)
    v := 3
    time.advance(100)
    out.toSeq shouldBe Seq(2, 3)
    c.cancel
    time.pendingTasks shouldBe 0
  }

  test("emit a new value that equals the previous one") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val out                        = ArrayBuffer.empty[Int]
    val c                          = v.debounce(100).subscribe(out += _)
    time.advance(100)
    v.forceSet(1)
    time.advance(100)
    c.cancel
    out.toSeq shouldBe Seq(1, 1)
  }

  test("flush the waiting value when the source completes") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(Rx.sequence(1, 2, 3).debounce(100))(events += _)
    events.toSeq shouldBe Seq(OnNext(3), OnCompletion)
    time.pendingTasks shouldBe 0
  }

  test("flush the waiting value when the source fails") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val e                          = IllegalStateException("boom")
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(Rx.concat(Rx.single(1), Rx.exception[Int](e)).debounce(100))(events += _)
    events.toSeq shouldBe Seq(OnNext(1), OnFailure(e))
    time.pendingTasks shouldBe 0
  }

  test("emit nothing for an empty source") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(Rx.empty[Int].debounce(100))(events += _)
    events.toSeq shouldBe Seq(OnCompletion)
  }

  test("pass an error at once and keep the waiting value") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val events                     = ArrayBuffer.empty[String]
    val rx                         = v.map { x =>
      if x == 2 then
        throw IllegalStateException("boom")
      x
    }
    val c =
      RxRunner.runContinuously(rx.debounce(100)) {
        case OnNext(x) =>
          events += x.toString
        case OnError(e) =>
          events += e.getMessage
        case _ =>
      }
    v := 2
    events.toSeq shouldBe Seq("boom")
    time.advance(100)
    c.cancel
    events.toSeq shouldBe Seq("boom", "1")
  }

  test("drop the waiting value when cancelled") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val out                        = ArrayBuffer.empty[Int]
    v.debounce(100).subscribe(out += _).cancel
    time.pendingTasks shouldBe 0
    time.advance(100)
    out.toSeq shouldBe Seq.empty
  }

  test("stop the source and the timer when the downstream stops") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(v.debounce(100).take(1))(events += _)
    time.advance(100)
    v := 2
    time.pendingTasks shouldBe 0
    time.advance(100)
    events.toSeq shouldBe Seq(OnNext(1), OnCompletion)
  }

  test("debounce a value set by the subscriber") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val out                        = ArrayBuffer.empty[Int]
    val c                          = v
      .debounce(100)
      .subscribe { x =>
        out += x
        if x == 1 then
          v := 2
      }
    time.advance(100)
    out.toSeq shouldBe Seq(1)
    time.advance(100)
    out.toSeq shouldBe Seq(1, 2)
    c.cancel
  }

  test("drop the waiting value when the downstream stops at an error") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val saved                      = ArrayBuffer.empty[Int]
    val failures                   = ArrayBuffer.empty[RxEvent]
    val rx                         = v.map { x =>
      if x == 2 then
        throw IllegalStateException("boom")
      x
    }
    RxRunner.run(rx.debounce(100).map(saved += _))(failures += _)
    v := 2
    time.pendingTasks shouldBe 0
    time.advance(100)
    saved.toSeq shouldBe Seq.empty
    failures.size shouldBe 1
  }

  test("deliver the end after the value being emitted") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val log                        = ArrayBuffer.empty[String]
    val c                          =
      RxRunner.runContinuously(v.debounce(100)) {
        case OnNext(x) =>
          log += s"start ${x}"
          if x == 1 then
            // The source changes and ends while this value is being emitted
            v := 2
            v.stop()
          log += s"finish ${x}"
        case OnCompletion =>
          log += "end"
        case _ =>
      }
    time.advance(100)
    c.cancel
    log.toSeq shouldBe Seq("start 1", "finish 1", "start 2", "finish 2", "end")
    time.pendingTasks shouldBe 0
  }

  test("deliver the end when the subscriber throws while it is held") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val log                        = ArrayBuffer.empty[String]
    val c                          =
      RxRunner.runContinuously(v.debounce(100)) {
        case OnNext(x) =>
          log += x.toString
          if x == 1 then
            v := 2
            v.stop()
            throw IllegalStateException("boom")
        case OnCompletion =>
          log += "end"
        case _ =>
      }
    try
      time.advance(100)
    catch
      case e: IllegalStateException =>
        log += e.getMessage
    c.cancel
    log.toSeq shouldBe Seq("1", "2", "end", "boom")
    time.pendingTasks shouldBe 0
  }

  test("with flatMap, cancel the work of an older value") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val query                      = Rx.variable("a")
    val out                        = ArrayBuffer.empty[String]
    val c                          = query
      .debounce(100)
      .flatMap(q => Rx.delay(500, java.util.concurrent.TimeUnit.MILLISECONDS).map(_ => q))
      .subscribe(out += _)
    time.advance(100)
    query := "ab"
    time.advance(100)
    time.advance(500)
    c.cancel
    out.toSeq shouldBe Seq("ab")
  }

end RxDebounceTest
