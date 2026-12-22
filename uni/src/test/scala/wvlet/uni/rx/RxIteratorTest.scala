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

class RxIteratorTest extends UniTest:

  /** Records when it is opened, read, and closed */
  private class Source(n: Int = Int.MaxValue, failAt: Int = -1, failOnClose: Boolean = false)
      extends AutoCloseable:
    var log: Vector[String]  = Vector("open")
    def items: Iterator[Int] = Iterator
      .from(1)
      .takeWhile(_ <= n)
      .map { i =>
        if i == failAt then
          throw IllegalStateException("read failed")
        log :+= s"read ${i}"
        i
      }

    override def close(): Unit =
      log :+= "close"
      if failOnClose then
        throw IllegalStateException("close failed")

  private def events(rx: Rx[?]): Seq[String] =
    var seen = Vector.empty[String]
    RxRunner.runContinuously(rx) {
      case OnNext(v) =>
        seen :+= v.toString
      case OnError(e) =>
        seen :+= s"error ${e.getMessage}"
      case OnFailure(e) =>
        seen :+= s"failure ${e.getMessage}"
      case OnCompletion =>
        seen :+= "end"
    }
    seen

  test("read each element after the one before was handled") {
    val s = Source(n = 2)
    Rx.fromResource(s)(_.items)
      .run { i =>
        s.log :+= s"handle ${i}"
      }
    s.log shouldBe Seq("open", "read 1", "handle 1", "read 2", "handle 2", "close")
  }

  test("evaluate the iterator again for each subscription") {
    val rx = Rx.fromIterator(Iterator(1, 2, 3))
    events(rx) shouldBe Seq("1", "2", "3", "end")
    events(rx) shouldBe Seq("1", "2", "3", "end")
  }

  test("close the resource when the downstream wants no more") {
    val s = Source()
    events(Rx.fromResource(s)(_.items).take(2)) shouldBe Seq("1", "2", "end")
    s.log shouldBe Seq("open", "read 1", "read 2", "close")

    val once = Source()
    RxRunner.runOnce(Rx.fromResource(once)(_.items).map(_ + 1))(_ => ())
    once.log shouldBe Seq("open", "read 1", "close")
  }

  test("close the resource when a read fails") {
    val s = Source(failAt = 2)
    events(Rx.fromResource(s)(_.items)) shouldBe Seq("1", "failure read failed")
    s.log.last shouldBe "close"
  }

  test("fail the stream when the open, the read function, or the close fails") {
    def noSource: Source = throw IllegalStateException("open failed")
    events(Rx.fromResource(noSource)(_.items)) shouldBe Seq("failure open failed")

    val s = Source()
    events(
      Rx.fromResource(s)(_ => (throw IllegalStateException("no iterator")): Iterator[Int])
    ) shouldBe Seq("failure no iterator")
    s.log shouldBe Seq("open", "close")

    events(Rx.fromResource(Source(n = 1, failOnClose = true))(_.items)) shouldBe
      Seq("1", "failure close failed")
  }

  test("keep every element of nested iterators") {
    val rx = Rx.fromIterator(Iterator(1, 2)).flatMap(i => Rx.fromIterator(Iterator(i, i * 10)))
    events(rx) shouldBe Seq("1", "10", "2", "20", "end")
  }

  /** Cancel an endless stream from its third event, and return the events it delivered */
  private def cancelAtThird(rx: Rx[?]): Seq[Any] =
    var seen = Vector.empty[Any]
    RxRunner.runCancelable(rx) { subscription =>
      {
        case OnNext(v) =>
          seen :+= v
          if seen.size == 3 then
            subscription.cancel
        case other =>
          seen :+= other
      }
    }
    seen

  test("cancel a synchronous source from its own effect") {
    val s = Source()
    cancelAtThird(Rx.fromResource(s)(_.items)) shouldBe Seq(1, 2, 3)
    s.log.takeRight(2) shouldBe Seq("read 3", "close")

    val nested = Source()
    cancelAtThird(Rx.fromResource(nested)(_.items).flatMap(i => Rx.fromSeq(Seq(i, -i)))) shouldBe
      Seq(1, -1, 2)
    nested.log.last shouldBe "close"

    var hooks = 0
    val outer = Source()
    cancelAtThird(Rx.fromResource(outer)(_.items).onCancel(hooks += 1)) shouldBe Seq(1, 2, 3)
    hooks shouldBe 1
  }

  test("cancel a synchronous source that emits nothing") {
    val s            = Source()
    var subscription = Cancelable.empty
    RxRunner.runCancelable(
      Rx.fromResource(s)(_.items)
        .filter { i =>
          if i == 5 then
            subscription.cancel
          false
        }
    ) { c =>
      subscription = c
      _ => ()
    }
    s.log.takeRight(2) shouldBe Seq("read 5", "close")
  }

  test("cancel a synchronous source that started from a later event") {
    val s       = Source()
    val trigger = Rx.queue[Int]()
    var seen    = Vector.empty[Any]
    RxRunner.runCancelable(trigger.flatMap(_ => Rx.fromResource(s)(_.items))) { subscription =>
      {
        case OnNext(v) =>
          seen :+= v
          if seen.size == 3 then
            subscription.cancel
        case _ =>
      }
    }
    seen shouldBe Seq.empty
    trigger.put(1)
    seen shouldBe Seq(1, 2, 3)
    s.log.last shouldBe "close"
  }

end RxIteratorTest
