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
package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.{DomNode, RxElement}
import wvlet.uni.dom.all.{div, styleAttr}
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.ui.base.{Rect, Side}

import scala.concurrent.{ExecutionContext, Promise}
import scala.language.implicitConversions

/** Long menus and lists beside a trigger that has little room on either side. */
class OverlayRoomTest extends DomTestSupport:

  private val items = (1 to 60).map(i => s"Item ${i}")
  // Kept free between an overlay and the window edges
  private val margin = 8

  // Layout checks need uni-ui.css; other test classes share the page, so remove it afterwards
  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  /** Just below the middle of the window, where a 360px list fits on neither side. */
  private def midWindow(content: DomNode): RxElement = div(
    styleAttr -> s"position: fixed; left: 0; top: ${dom.window.innerHeight / 2}px",
    content
  )

  private def open(selector: String): dom.HTMLElement = dom
    .document
    .querySelector(s"${selector}:not([data-state='closed'])")
    .asInstanceOf[dom.HTMLElement]

  private def shouldBeInWindow(list: dom.Element): Unit =
    val r = Rect.of(list)
    (r.y >= margin) shouldBe true
    (r.bottom <= dom.window.innerHeight - margin) shouldBe true

  private def shouldBeInView(row: dom.Element, list: dom.Element): Unit =
    val r = Rect.of(row)
    val l = Rect.of(list)
    (r.height > 0) shouldBe true
    (r.y >= l.y) shouldBe true
    (r.bottom <= l.bottom) shouldBe true

  private def menu(side: Side = Side.Bottom): Menu = Menu(
    Rx.variable(false),
    trigger = Button("Open"),
    entries = items.map(i => MenuItem(i))
  ).withSide(side)

  /** Two frames: an open overlay looks for a moved trigger once per frame. */
  private def nextFrame(): Rx[Unit] =
    val p = Promise[Unit]()
    dom
      .window
      .requestAnimationFrame(_ => dom.window.requestAnimationFrame(_ => p.success(())): Unit): Unit
    Rx.future(p.future)(using ExecutionContext.parasitic)

  test("a long select list shrinks to the room beside its trigger and shows the chosen option") {
    val m = mount(midWindow(Select(Rx.variable("Item 40"), items, (s: String) => s)))
    fireEvent.click(m.get("button"))
    settle().map { _ =>
      val list = open(".uni-listbox")
      shouldBeInWindow(list)
      shouldBeInView(list.querySelector("[aria-selected='true']"), list)
    }
  }

  test("a long menu shrinks to the room beside its trigger and shows the focused item") {
    val m = mount(midWindow(menu()))
    // ArrowUp opens the menu at its last item
    fireEvent.keyDown(m.get("button"), "ArrowUp")
    settle().map { _ =>
      val list = open(".uni-menu")
      shouldBeInWindow(list)
      dom.document.activeElement.textContent shouldContain "Item 60"
      shouldBeInView(dom.document.activeElement, list)
    }
  }

  test("a long context menu shrinks to the room beside the pointer") {
    val m = mount(ContextMenu(div("Message"), entries = items.map(i => MenuItem(i))))
    fireEvent.contextMenu(
      m.getByText("Message"),
      clientX = 40,
      clientY = (dom.window.innerHeight / 2).toInt
    )
    settle().map(_ => shouldBeInWindow(open(".uni-menu")))
  }

  test("a menu that opens sideways is limited by the window height, not by the room on its side") {
    val m = mount(midWindow(menu(Side.Right)))
    fireEvent.click(m.get("button"))
    settle().map { _ =>
      val list = open(".uni-menu")
      list.getAttribute("data-side") shouldBe "right"
      shouldBeInWindow(list)
      list.offsetHeight shouldBe math.min(360, dom.window.innerHeight.toInt - 2 * margin)
    }
  }

  test("a list that gets shorter while open keeps the highlighted row in view") {
    val m = mount(midWindow(menu()))
    fireEvent.click(m.get("button"))
    settle().flatMap { _ =>
      val list = open(".uni-menu")
      val rows = list.querySelectorAll("[role=menuitem]")
      // The last row that is fully in view at the bottom of the list
      val row = (0 until rows.length)
        .map(rows(_).asInstanceOf[dom.HTMLElement])
        .filter(r => Rect.of(r).bottom <= Rect.of(list).bottom - 1)
        .last
      row.focus()
      val height = list.offsetHeight
      // A larger trigger halfway down leaves less room on both sides
      m.get("button").asInstanceOf[dom.HTMLElement].style.cssText =
        "height: 300px; margin-top: -150px"
      nextFrame().map { _ =>
        (list.offsetHeight < height) shouldBe true
        shouldBeInWindow(list)
        shouldBeInView(row, list)
      }
    }
  }

end OverlayRoomTest
