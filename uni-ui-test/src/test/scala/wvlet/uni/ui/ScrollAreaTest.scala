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
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx

import scala.language.implicitConversions
import scala.scalajs.js

class ScrollAreaTest extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  // An app's unlayered scrollbar styling, as in the gallery, must not bring the scrollbar back
  stylesheet.textContent = UniUiCss.text + "\n* { scrollbar-width: thin; }"

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private def area(contentWidth: Int) = mount(
    div(
      styleAttr -> "width: 200px",
      ScrollArea(div(styleAttr -> s"width: ${contentWidth}px; height: 40px", "content"))
    )
  )

  test("the thumb is sized and placed by the part of the content in view") {
    ScrollArea.thumb(200, 200, 0) shouldBe None
    ScrollArea.thumb(200, 800, 0) shouldBe Some((50.0, 0.0))
    ScrollArea.thumb(200, 800, 600) shouldBe Some((50.0, 150.0))
    // Along a bar shorter than the view
    ScrollArea.thumb(200, 800, 600, track = Some(180)) shouldBe Some((45.0, 135.0))
    // Very wide content keeps a thumb to grab
    ScrollArea.thumb(200, 100000, 0).map(_._1) shouldBe Some(ScrollArea.minThumbWidth)
  }

  test("a scroll area takes no room below its content and moves its thumb as it scrolls") {
    val m     = area(800)
    val root  = m.get(".uni-scroll-area").asInstanceOf[dom.HTMLElement]
    val view  = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val thumb = m.get(".uni-scroll-area__thumb").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      // No scrollbar strip: the area is exactly as tall as its content
      root.offsetHeight shouldBe 40
      dom.window.getComputedStyle(view).getPropertyValue("scrollbar-width") shouldBe "none"
      view.clientWidth shouldBe 200
      thumb.style.display shouldBe "block"
      // A quarter of the bar, which is 2px short of the area on each side
      thumb.style.width shouldBe "49px"
      m.get(".uni-scroll-area__bar").getAttribute("aria-hidden") shouldBe "true"
      // Hidden until the pointer is on the area
      dom.window.getComputedStyle(thumb).opacity shouldBe "0"
      view.scrollLeft = 600
      fireEvent.dispatch(view, dom.Event("scroll"))
      thumb.style.transform shouldBe "translateX(147px)"
    }
  }

  test("a scroll area whose content fits shows no thumb and is as wide as the content") {
    val m = area(120)
    settle().map { _ =>
      m.get(".uni-scroll-area__thumb").asInstanceOf[dom.HTMLElement].style.display shouldBe "none"
      m.get(".uni-scroll-area").asInstanceOf[dom.HTMLElement].offsetWidth shouldBe 120
    }
  }

  test("a scroll area with withVerticalScroll has a thumb for each direction") {
    val m = mount(
      ScrollArea(div(styleAttr -> "width: 800px; height: 1000px")).withVerticalScroll()(
        styleAttr += "width: 200px; max-height: 210px"
      )
    )
    val root   = m.get(".uni-scroll-area").asInstanceOf[dom.HTMLElement]
    val view   = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val thumbs = m.queryAll(".uni-scroll-area__thumb").map(_.asInstanceOf[dom.HTMLElement])
    settle().map { _ =>
      root.offsetHeight shouldBe 210
      view.clientHeight shouldBe 210
      view.clientWidth shouldBe 200
      thumbs.size shouldBe 2
      view.scrollTop = 790
      view.scrollLeft = 600
      fireEvent.dispatch(view, dom.Event("scroll"))
      val area = root.getBoundingClientRect()
      val x    = thumbs(0).getBoundingClientRect()
      val y    = thumbs(1).getBoundingClientRect()
      // At their ends, both stay inside the area and apart from each other
      (x.right <= area.right && x.bottom <= area.bottom) shouldBe true
      (y.right <= area.right && y.bottom <= area.bottom) shouldBe true
      (x.right <= y.left && y.bottom <= x.top) shouldBe true
      (y.height > y.width && x.width > x.height) shouldBe true
    }
  }

  test("a scroll area without withVerticalScroll has no vertical thumb") {
    val m = area(800)
    settle().map { _ =>
      m.queryAll(".uni-scroll-area__thumb").size shouldBe 1
    }
  }

  private case class Item(id: Int)

  // Six 100px columns in a 200px wide area
  private def wideTable(direction: String) = mount(
    div(
      dir       -> direction,
      styleAttr -> "width: 200px",
      ScrollArea(
        DataTable(
          Rx.const(Seq(Item(1), Item(2))),
          key = _.id,
          columns = (1 to 6).map(i =>
            Column[Item](s"c${i}", s"C${i}", cell = r => span(s"${r.id}-${i}")).withWidth("100px")
          )
        )(styleAttr += "width: max-content")
      )
    )
  )

  test("keyboard column moves in a table scroll the area around it") {
    val m     = wideTable("ltr")
    val view  = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.offsetWidth shouldBe 600
      table.focus()
      fireEvent.keyDown(table, "ArrowRight")
      view.scrollLeft shouldBe 0
      fireEvent.keyDown(table, "ArrowRight")
      view.scrollLeft shouldBe 100
      fireEvent.keyDown(table, "End")
      view.scrollLeft shouldBe 400
      // The header row too
      fireEvent.keyDown(table, "ArrowUp")
      fireEvent.keyDown(table, "Home")
      view.scrollLeft shouldBe 0
    }
  }

  test("keyboard column moves scroll the area in a right-to-left table") {
    val m     = wideTable("rtl")
    val view  = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      // The last column is at the left edge, where scrollLeft is negative
      fireEvent.keyDown(table, "End")
      view.scrollLeft shouldBe -400
      (1 to 2).foreach(_ => fireEvent.keyDown(table, "ArrowRight"))
      view.scrollLeft shouldBe -300
      fireEvent.keyDown(table, "Home")
      view.scrollLeft shouldBe 0
    }
  }

  test("a press on a widget in a partly visible column doesn't scroll the area, and Enter does") {
    val m = mount(
      div(
        styleAttr -> "width: 200px",
        ScrollArea(
          DataTable(
            Rx.const(Seq(Item(1))),
            key = _.id,
            columns = Seq(
              Column[Item]("a", "A", cell = _ => button("Go")).withWidth("300px").alignEnd,
              Column[Item]("b", "B", cell = r => span(r.id.toString)).withWidth("300px")
            )
          )(styleAttr += "width: max-content")
        )
      )
    )
    val view  = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      view.scrollLeft = 150
      // As a mouse press focuses it, without the browser's scrolling
      val go = m.getByText("Go").asInstanceOf[js.Dynamic]
      go.focus(js.Dynamic.literal(preventScroll = true))
      (dom.document.activeElement eq m.getByText("Go")) shouldBe true
      view.scrollLeft shouldBe 150
      table.asInstanceOf[js.Dynamic].focus(js.Dynamic.literal(preventScroll = true))
      fireEvent.keyDown(table, "Enter")
      (dom.document.activeElement eq m.getByText("Go")) shouldBe true
      view.scrollLeft shouldBe 0
    }
  }

end ScrollAreaTest
