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

import scala.collection.mutable

/**
  * merge, parFlatMap, parMapN, race, and parSequence on every platform. Tests return Rx, so they
  * also run on Scala.js.
  */
class RxMergeTest extends UniTest:

  // Collect every value; emits once the stream completes
  private def collect[A](rx: Rx[A]): Rx[Seq[A]] =
    val values = mutable.ArrayBuffer.empty[A]
    rx.tap(v => values.synchronized(values += v))
      .lastOption
      .toRx
      .map(_ => values.synchronized(values.toSeq))

  // The first error of a stream whose sources are all synchronous
  private def errorOf(rx: Rx[Int]): Option[String] =
    var error: Option[String] = None
    RxRunner.run(rx) {
      case OnFailure(e) if error.isEmpty =>
        error = Some(e.getMessage)
      case _ =>
    }
    error

  test("merge emits the values of every source and completes after all of them") {
    collect(Rx.fromSeq(Seq(1, 2, 3)).merge(Rx.fromSeq(Seq(4, 5)))).map { values =>
      values.sorted shouldBe Seq(1, 2, 3, 4, 5)
    }
  }

  test("RxParallel.merge of several sources") {
    collect(RxParallel.merge(Seq(Rx.single(1), Rx.empty[Int], Rx.fromSeq(Seq(2, 3))))).map {
      values =>
        values.sorted shouldBe Seq(1, 2, 3)
    }
  }

  test("merge reports the first error") {
    errorOf(Rx.fromSeq(Seq(1, 2)).merge(Rx.exception[Int](IllegalStateException("boom")))) shouldBe
      Some("boom")
  }

  test("take stops a merge of sources that never complete") {
    collect(Rx.variable(1).merge(Rx.variable(2)).take(2)).map { values =>
      values.sorted shouldBe Seq(1, 2)
    }
  }

  test("merge completes after the downstream recovers from an error") {
    collect(
      Rx.fromSeq(Seq(1, 2))
        .merge(Rx.exception[Int](IllegalStateException("boom")))
        .recover { case _: IllegalStateException =>
          0
        }
    ).map { values =>
      values.sorted shouldBe Seq(0, 1, 2)
    }
  }

  test("merge does not subscribe sources after it has stopped") {
    var subscribed = 0
    collect(
      Rx.single(1)
        .merge(
          Rx.single {
            subscribed += 1;
            2
          }
        )
        .take(1)
    ).map { values =>
      values shouldBe Seq(1)
      subscribed shouldBe 0
    }
  }

  test("merge keeps running after an error") {
    val a      = Rx.variable(1)
    val b      = Rx.variable(10)
    val events = mutable.ArrayBuffer.empty[RxEvent]
    val c      =
      RxRunner.runContinuously(
        a.merge(b)
          .map(x =>
            if x == 2 then
              throw IllegalStateException("once")
            else
              x
          )
      )(ev => events += ev)
    a := 2
    a := 3
    c.cancel
    events.collect { case OnNext(v) =>
      v
    } shouldBe Seq(1, 10, 3)
    events.count(_.isInstanceOf[OnError]) shouldBe 1
  }

  test("parFlatMap emits every nested value and completes") {
    collect(Rx.fromSeq(1 to 5).parFlatMap(2)(i => Rx.fromSeq(Seq(i, i * 10)))).map { values =>
      values.sorted shouldBe Seq(1, 2, 3, 4, 5, 10, 20, 30, 40, 50)
    }
  }

  test("parFlatMap of an empty stream completes") {
    Rx.empty[Int].parFlatMap(2)(i => Rx.single(i)).lastOption.toRx.map(_ shouldBe None)
  }

  test("parFlatMap reports an error from the function or a nested stream") {
    val fromF =
      Rx.fromSeq(1 to 3)
        .parFlatMap(2)(i =>
          if i == 2 then
            throw IllegalStateException("f")
          else
            Rx.single(i)
        )
    val fromNested =
      Rx.fromSeq(1 to 3)
        .parFlatMap(2)(i =>
          if i == 2 then
            Rx.exception[Int](IllegalStateException("nested"))
          else
            Rx.single(i)
        )
    errorOf(fromF) shouldBe Some("f")
    errorOf(fromNested) shouldBe Some("nested")
  }

  test("a failed nested stream ends parFlatMap; recover then completes it") {
    collect(
      Rx.fromSeq(1 to 3)
        .parFlatMap(2)(i =>
          if i == 2 then
            Rx.exception[Int](IllegalStateException("x"))
          else
            Rx.single(i)
        )
        .recover { case _: IllegalStateException =>
          0
        }
    ).map { values =>
      values.sorted shouldBe Seq(0, 1)
    }
  }

  test("recover inside the nested stream keeps parFlatMap running") {
    collect(
      Rx.fromSeq(1 to 3)
        .parFlatMap(2)(i =>
          if i == 2 then
            Rx.exception[Int](IllegalStateException("x"))
              .recover { case _: IllegalStateException =>
                0
              }
          else
            Rx.single(i)
        )
    ).map { values =>
      values.sorted shouldBe Seq(0, 1, 3)
    }
  }

  test("parFlatMap rejects a non-positive parallelism") {
    intercept[IllegalArgumentException] {
      Rx.single(1).parFlatMap(0)(Rx.single(_))
    }
  }

  test("parMapN maps every value") {
    collect(Rx.fromSeq(1 to 10).parMapN(3)(_ * 2)).map { values =>
      values.sorted shouldBe (1 to 10).map(_ * 2)
    }
  }

  test("race returns the first result") {
    RxParallel
      .race(Rx.single(1), Rx.delay(200, java.util.concurrent.TimeUnit.MILLISECONDS).map(_ => 2))
      .map(_ shouldBe 1)
  }

  test("race reports an error that comes first") {
    RxParallel
      .race(
        Rx.exception[Int](IllegalStateException("boom")),
        Rx.delay(200, java.util.concurrent.TimeUnit.MILLISECONDS).map(_ => 2)
      )
      .map(_ => "no error")
      .recover { case e: IllegalStateException =>
        e.getMessage
      }
      .map(_ shouldBe "boom")
  }

  test("parSequenceN collects results in input order") {
    RxParallel
      .parSequenceN(2)(
        Seq(
          Rx.delay(50, java.util.concurrent.TimeUnit.MILLISECONDS).map(_ => 1),
          Rx.single(2),
          Rx.single(3)
        )
      )
      .map(_ shouldBe Seq(1, 2, 3))
  }

  test("parSequence of an empty sequence") {
    RxParallel.parSequence(Seq.empty[Rx[Int]]).map(_ shouldBe Seq.empty)
  }

  test("parSequence fails with the first error") {
    RxParallel
      .parSequence(Seq(Rx.single(1), Rx.exception[Int](IllegalStateException("bad"))))
      .map(_ => "no error")
      .recover { case e: IllegalStateException =>
        e.getMessage
      }
      .map(_ shouldBe "bad")
  }

  test("parTraverse and parZip") {
    RxParallel
      .parTraverse(Seq(1, 2, 3))(i => Rx.single(i * 10))
      .join(Rx.single(1).parZip(Rx.single("a")))
      .map(_ shouldBe (Seq(10, 20, 30), (1, "a")))
  }

  test("merge and parFlatMap of long synchronous streams do not grow the stack") {
    val n        = 20000
    val expected = n.toLong * (n + 1) / 2
    Seq(
      Rx.fromSeq(1 to n).merge(Rx.fromSeq(1 to n)).map(_.toLong),
      Rx.fromSeq(1 to 2).parFlatMap(1)(_ => Rx.fromSeq(1 to n)).map(_.toLong),
      Rx.fromSeq(1 to n).parFlatMap(1)(i => Rx.fromSeq(Seq(i, i))).map(_.toLong)
    ).foreach { rx =>
      var sum = 0L
      var end = 0
      RxRunner.run(rx) {
        case OnNext(v) =>
          sum += v.toString.toLong
        case OnCompletion =>
          end += 1
        case _ =>
      }
      sum shouldBe expected * 2
      end shouldBe 1
    }
  }

  test("a re-entrant event is delivered before its source continues") {
    val a      = RxQueue[Int]()
    val b      = RxQueue[Int]()
    val events = mutable.ArrayBuffer.empty[String]
    RxRunner.run(a.merge(b)) {
      case OnNext(1) =>
        events += "1 starts"
        b.put(2)
        a.stop()
        b.stop()
        events += "1 ends"
      case OnNext(v) =>
        events += v.toString
      case ev =>
        events += (
          if ev == OnCompletion then
            "completion"
          else
            "failure"
        )
    }
    a.put(1)
    events.toSeq shouldBe Seq("1 starts", "2", "1 ends", "completion")
  }

  test("a parallel step started from another one's value, end, or error") {
    def failing: Rx[Int] = RxParallel
      .parSequenceN(2)(
        Seq(Rx.single(1), Rx.exception[Int](IllegalStateException("bad")), Rx.single(3))
      )
      .map(_.sum)
    def load(v: Int): Rx[Int] = RxParallel
      .parSequenceN(2)(
        Seq(Rx.single(v), Rx.single(v).merge(Rx.single(v)).lastOption.toRx.map(_.get), Rx.single(v))
      )
      .map(_.sum)
    load(1)
      .flatMap(v => load(v))
      .flatMap(v =>
        failing.recover { case _: IllegalStateException =>
          v + 1
        }
      )
      .flatMap(_ => failing)
      .recoverWith { case _: IllegalStateException =>
        load(5)
      }
      .map(_ shouldBe 15)
  }

  test("Rx.parallel is RxParallel") {
    (Rx.parallel eq RxParallel) shouldBe true
  }

end RxMergeTest
