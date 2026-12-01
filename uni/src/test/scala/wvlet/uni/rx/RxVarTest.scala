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

class RxVarTest extends UniTest:

  test("skip a subscriber cancelled during the delivery") {
    val v      = Rx.variable(0)
    val events = List.newBuilder[Int]
    var second = Cancelable.empty
    v.foreach { x =>
      if x == 1 then
        second.cancel
    }
    second = v.foreach(events += _)
    v := 1
    events.result() shouldBe List(0)
  }

  test("flatMap over the same variable ends on the latest value") {
    val v      = Rx.variable(true)
    val events = List.newBuilder[String]
    v.flatMap(x => v.map(y => s"${x}/${y}")).runContinuously(events += _)
    v := false
    events.result() shouldBe List("true/true", "false/false")
  }

  test("cancel only one of two subscriptions of the same function") {
    val v     = Rx.variable(0)
    var count = 0
    val f     = (_: RxEvent) => count += 1
    v.foreachEvent(f)
    val c = v.foreachEvent(f)
    c.cancel
    c.cancel
    v := 1
    count shouldBe 3
  }

end RxVarTest
