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

class RxDistinctUntilChangedTest extends UniTest:

  case class State(id: Int, title: String)

  test("skip a derived value that did not change") {
    val state = Rx.variable(State(1, "a"))
    val out   = ArrayBuffer.empty[String]
    val c     = state.map(_.title).distinctUntilChanged.subscribe(out += _)
    state := State(2, "a")
    state := State(3, "b")
    state := State(4, "a")
    c.cancel
    out.toSeq shouldBe Seq("a", "b", "a")
  }

  test("compare a key and emit the whole value") {
    val state = Rx.variable(State(1, "a"))
    val out   = ArrayBuffer.empty[State]
    val c     = state.distinctUntilChangedBy(_.id).subscribe(out += _)
    state := State(1, "b")
    state := State(2, "b")
    c.cancel
    out.toSeq shouldBe Seq(State(1, "a"), State(2, "b"))
  }

  test("keep the previous value per subscription") {
    val v      = Rx.variable(1)
    val rx     = v.map(_ % 2).distinctUntilChanged
    val first  = ArrayBuffer.empty[Int]
    val second = ArrayBuffer.empty[Int]
    val c1     = rx.subscribe(first += _)
    v := 3
    val c2 = rx.subscribe(second += _)
    v := 4
    c1.cancel
    c2.cancel
    first.toSeq shouldBe Seq(1, 0)
    second.toSeq shouldBe Seq(1, 0)
  }

  test("emit a first value of null") {
    val v   = Rx.variable[String](null)
    val out = ArrayBuffer.empty[String]
    val c   = v.distinctUntilChanged.subscribe(out += _)
    v.forceSet(null)
    v := "a"
    c.cancel
    out.toSeq shouldBe Seq(null, "a")
  }

  test("compare with the latest value when the subscriber updates the source") {
    val v   = Rx.variable(1)
    val out = ArrayBuffer.empty[Int]
    val c   = v
      .distinctUntilChanged
      .subscribe { x =>
        out += x
        if x == 2 then
          v := 3
      }
    v := 2
    v.forceSet(3)
    c.cancel
    out.toSeq shouldBe Seq(1, 2, 3)
  }

  test("keep the previous key after a key function fails") {
    val v      = Rx.variable(1)
    val out    = ArrayBuffer.empty[Int]
    val errors = ArrayBuffer.empty[Throwable]
    val c      =
      RxRunner.runContinuously(
        v.distinctUntilChangedBy { x =>
          if x == 2 then
            throw IllegalStateException("boom")
          x % 10
        }
      ) {
        case OnNext(x) =>
          out += x.asInstanceOf[Int]
        case OnError(e) =>
          errors += e
        case _ =>
      }
    v := 2
    v := 11
    v := 3
    c.cancel
    out.toSeq shouldBe Seq(1, 3)
    errors.size shouldBe 1
  }

end RxDistinctUntilChangedTest
