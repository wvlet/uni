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
package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.language.implicitConversions

class RxComputedDomTest extends UniTest:

  test("an outer section goes before the inner section that reads the same variable") {
    val sel    = Rx.variable(Option("a"))
    val isOpen = Rx.computed(sel)(_.isDefined)
    var reads  = 0
    val (n, c) = DomRenderer.createNode(
      div(
        isOpen.map { open =>
          if open then
            span(
              sel.map { s =>
                reads += 1
                s.get
              }
            )
          else
            span("closed")
        }
      )
    )
    n.textContent shouldBe "a"
    sel := None
    n.textContent shouldBe "closed"
    reads shouldBe 1
    sel := Some("b")
    n.textContent shouldBe "b"
    c.cancel
  }

  test("sections and attributes render once per change, and stop on cancel") {
    val order = Rx.variable((10, 1))
    var runs  = 0
    val total =
      Rx.computed(order) { (p, n) =>
        runs += 1
        p * n
      }
    val (n, c) = DomRenderer.createNode(
      div(titleAttr -> total.map(_.toString), total.map(t => span(t.toString)))
    )
    order := (20, 3)
    val e = n.asInstanceOf[dom.HTMLElement]
    e.textContent shouldBe "60"
    e.getAttribute("title") shouldBe "60"
    runs shouldBe 2
    c.cancel
    order := (30, 3)
    e.textContent shouldBe "60"
    runs shouldBe 2
  }

end RxComputedDomTest
