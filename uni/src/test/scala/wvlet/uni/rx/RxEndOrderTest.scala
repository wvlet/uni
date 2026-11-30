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

/**
  * The order of values, errors, and ends in the operators that emit a held value from a timer or a
  * frame. See RxDebounceTest for debounce.
  */
class RxEndOrderTest extends UniTest:

  // Both operators emit on the 100 ms tick of the manual clock
  private case class Op(
      name: String,
      run: (Rx[Int], ManualTimeProvider) => Rx[Int],
      flushesOnError: Boolean
  )

  private val ops = Seq(
    Op("throttleLast", (rx, time) => rx.throttleLast(100)(using time), flushesOnError = false),
    Op(
      "sampleFrame",
      (rx, time) => rx.sampleFrame(using RxFrameProvider.fromTime(100)(using time)),
      flushesOnError = true
    )
  )

  // Fails at the value 2
  private def failAtTwo(v: Rx[Int]): Rx[Int] = v.map { x =>
    if x == 2 then
      throw IllegalStateException("boom")
    x
  }

  for op <- ops do
    test(s"${op.name}: deliver the end after the value being emitted") {
      val time = RxTimeProvider.manual()
      val v    = Rx.variable(1)
      val log  = ArrayBuffer.empty[String]
      val c    =
        RxRunner.runContinuously(op.run(v, time)) {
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
      log.toSeq shouldBe Seq("start 1", "finish 1", "start 2", "finish 2", "end")
      time.pendingTasks shouldBe 0
      c.cancel
    }

    test(s"${op.name}: deliver the end when the subscriber throws while it is held") {
      val time = RxTimeProvider.manual()
      val v    = Rx.variable(1)
      val log  = ArrayBuffer.empty[String]
      val c    =
        RxRunner.runContinuously(op.run(v, time)) {
          case OnNext(x) =>
            log += s"start ${x}"
            if x == 1 then
              v := 2
              v.stop()
              log += s"throw ${x}"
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
      log.toSeq shouldBe Seq("start 1", "throw 1", "start 2", "end", "boom")
      time.pendingTasks shouldBe 0
    }

    test(s"${op.name}: drop the held end when the downstream stops at the value") {
      val time   = RxTimeProvider.manual()
      val v      = Rx.variable(1)
      val events = ArrayBuffer.empty[RxEvent]
      RxRunner().run(op.run(v, time)) { ev =>
        events += ev
        if ev == OnNext(1) then
          v := 2
          v.stop()
        RxResult.Stop
      }
      time.advance(100)
      time.advance(100)
      events.toSeq shouldBe Seq(OnNext(1))
      time.pendingTasks shouldBe 0
    }

    test(s"${op.name}: stop the timer when the downstream stops at an error") {
      val time     = RxTimeProvider.manual()
      val v        = Rx.variable(1)
      val saved    = ArrayBuffer.empty[Int]
      val failures = ArrayBuffer.empty[RxEvent]
      // run answers Stop to the first error
      RxRunner.run(op.run(failAtTwo(v), time).map(saved += _))(failures += _)
      v := 2
      v := 3
      time.pendingTasks shouldBe 0
      time.advance(100)
      saved.toSeq shouldBe (
        if op.flushesOnError then
          Seq(1)
        else
          Seq.empty
      )
      // With a flush, the first event is the flushed value's
      failures.count(_.isInstanceOf[OnFailure]) shouldBe 1
    }

    test(s"${op.name}: cancel the input when the downstream stops while it is being subscribed") {
      val time    = RxTimeProvider.manual()
      val v       = Rx.variable(2)
      var mapped  = 0
      val counted = v.map { x =>
        mapped += 1
        x
      }
      // The first value fails during the subscription, and the downstream stops there
      RxRunner().run(op.run(failAtTwo(counted), time))(_ => RxResult.Stop)
      time.pendingTasks shouldBe 0
      v := 3
      mapped shouldBe 1
    }

    test(s"${op.name}: cancel the input when the downstream stops at an error") {
      val time    = RxTimeProvider.manual()
      val v       = Rx.variable(1)
      var mapped  = 0
      val counted = v.map { x =>
        mapped += 1
        x
      }
      RxRunner().run(op.run(failAtTwo(counted), time))(_ => RxResult.Stop)
      v := 2
      mapped shouldBe 2
      v := 3
      mapped shouldBe 2
    }

    test(s"${op.name}: pass an error and continue") {
      val time   = RxTimeProvider.manual()
      val v      = Rx.variable(1)
      val events = ArrayBuffer.empty[String]
      val c      =
        RxRunner.runContinuously(op.run(failAtTwo(v), time)) {
          case OnNext(x) =>
            events += x.toString
          case OnError(e) =>
            events += e.getMessage
          case _ =>
        }
      v := 2
      time.advance(100)
      v := 3
      time.advance(100)
      c.cancel
      events.toSeq shouldBe (
        if op.flushesOnError then
          Seq("1", "boom", "3")
        else
          Seq("boom", "1", "3")
      )
    }
  end for

  test("sampleFrame: deliver an error after the value being emitted") {
    val time = RxTimeProvider.manual()
    val v    = Rx.variable(1)
    val log  = ArrayBuffer.empty[String]
    val rx   = failAtTwo(v).sampleFrame(using RxFrameProvider.fromTime(100)(using time))
    val c    =
      RxRunner.runContinuously(rx) {
        case OnNext(x) =>
          log += s"start ${x}"
          if x == 1 then
            v := 3
            v := 2
            // Held after the error: must not replace the value before it
            v := 4
          log += s"finish ${x}"
        case OnError(e) =>
          log += e.getMessage
        case _ =>
      }
    time.advance(100)
    log.toSeq shouldBe Seq("start 1", "finish 1", "start 3", "finish 3", "boom")
    time.advance(100)
    c.cancel
    log.toSeq.drop(5) shouldBe Seq("start 4", "finish 4")
  }

end RxEndOrderTest
