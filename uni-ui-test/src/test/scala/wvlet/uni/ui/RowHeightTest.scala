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
import wvlet.uni.ui.base.RowLayout

import scala.language.implicitConversions

/** Collections whose rows have different heights. */
class RowHeightTest extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private case class Item(id: Int, height: Int)
  // Heights 20, 40, 60, 20, ...: 40 on average
  private def items(n: Int): Seq[Item] = (0 until n).map(i => Item(i, 20 + 20 * (i % 3)))

  private def frames(): Rx[Unit] =
    val p = scala.concurrent.Promise[Unit]()
    dom.window.requestAnimationFrame(_ => dom.window.requestAnimationFrame(_ => p.success(())))
    Rx.future(p.future)(using scala.concurrent.ExecutionContext.parasitic)

  private def scrollTo(list: dom.HTMLElement, top: Double): Unit =
    list.scrollTop = top
    fireEvent.dispatch(list, dom.Event("scroll"))

  // Every pixel of the list's view shows a row, each where the heights above it put it
  private def checkRows(m: Mounted, list: dom.HTMLElement, rows: Seq[Item]): Unit =
    val tops  = rows.scanLeft(0)(_ + _.height)
    val shown = m.queryAll(".uni-list__row").map(_.asInstanceOf[dom.HTMLElement])
    shown.foreach { r =>
      val i = rows.indexWhere(_.id == r.textContent.toInt)
      r.offsetTop shouldBe tops(i)
      r.offsetHeight shouldBe rows(i).height
    }
    (shown.head.offsetTop <= list.scrollTop) shouldBe true
    val bottom = math.min(list.scrollTop + list.clientHeight, tops.last)
    (shown.last.offsetTop + shown.last.offsetHeight >= bottom) shouldBe true

  test("a layout finds the rows in view by their heights") {
    val v = RowLayout.Variable(Seq(20, 40, 0, 60))
    (0 to 4).map(v.top) shouldBe Seq(0.0, 20.0, 60.0, 60.0, 120.0)
    v.inView(0, 10) shouldBe (0, 1)
    v.inView(19, 2) shouldBe (0, 2)
    v.inView(59, 30) shouldBe (1, 3)
    // Past the end, as after rows went away
    v.inView(500, 100) shouldBe (3, 1)
    RowLayout.Variable(Nil).inView(0, 100) shouldBe (0, 1)
  }

  test("a virtual list places and scrolls rows of different heights") {
    val rows = Rx.variable(items(3000))
    val m    = mount(
      VirtualList(rows, rowHeight = 20, key = _.id, render = r => span(r.id.toString))
        .withRowHeights(_.height)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.scrollHeight shouldBe 3000 * 40
      checkRows(m, list, rows.get)
      Seq(35.0, 60001.0, 119800.0).foreach { y =>
        scrollTo(list, y)
        checkRows(m, list, rows.get)
      }
      (m.queryAll(".uni-list__row").size < 30) shouldBe true
      // Keys reveal the whole row
      list.focus()
      fireEvent.keyDown(list, "Home")
      list.scrollTop shouldBe 0
      (1 to 5).foreach(_ => fireEvent.keyDown(list, "ArrowDown"))
      // Rows 0 to 5 are 240px tall
      list.scrollTop shouldBe 40
      fireEvent.keyDown(list, "End")
      list.scrollTop shouldBe 119800
      m.get("[data-active=true]").textContent shouldBe "2999"
    }
  }

  test("new heights at the same scroll position show the rows that moved there") {
    val rows = Rx.variable(items(3000))
    val m    = mount(
      VirtualList(rows, rowHeight = 20, key = _.id, render = r => span(r.id.toString))
        .withRowHeights(_.height)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      scrollTo(list, 40000)
      rows.update(_.map(_.copy(height = 100)))
      list.scrollHeight shouldBe 300000
      scrollTo(list, 40000)
      checkRows(m, list, rows.get)
      rows.update(_.take(5))
      list.scrollHeight shouldBe 500
      checkRows(m, list, rows.get)
    }
  }

  test("PageDown and PageUp move by the view, not by a count of rows") {
    // Ten rows of 20px, then rows of 100px, in a 200px view
    val rows = (0 until 30).map(i =>
      Item(
        i,
        if i < 10 then
          20
        else
          100
      )
    )
    val m = mount(
      VirtualList(Rx.const(rows), rowHeight = 20, key = _.id, render = r => span(r.id.toString))
        .withRowHeights(_.height)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]

    def page(key: String): String =
      fireEvent.keyDown(list, key)
      m.get("[data-active=true]").textContent
    settle().map { _ =>
      list.focus()
      Seq.fill(3)(page("PageDown")) shouldBe Seq("10", "12", "14")
      Seq.fill(4)(page("PageUp")) shouldBe Seq("12", "10", "0", "0")
      fireEvent.keyDown(list, "End")
      page("PageDown") shouldBe "29"
    }
  }

  test("a list of one height moves a view per page key") {
    val m = mount(
      VirtualList(
        Rx.const((0 to 99).toSeq),
        rowHeight = 20,
        key = identity,
        render = i => span(i.toString)
      )(styleAttr += "height: 210px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      fireEvent.keyDown(list, "PageDown")
      m.get("[data-active=true]").textContent shouldBe "11"
      fireEvent.keyDown(list, "PageUp")
      m.get("[data-active=true]").textContent shouldBe "0"
    }
  }

  test("a table and a tree take row heights") {
    val rows = items(7)
    val m    = mount(
      div(
        DataTable(
          Rx.const(rows),
          key = _.id,
          columns = Seq(Column[Item]("id", "Id", cell = r => span(r.id.toString)))
        ).withRowHeights(_.height).withAutoHeight(maxRows = 5),
        Tree(
          Rx.const(rows),
          children = (_: Item) => Seq.empty[Item],
          key = (_: Item).id,
          render = (r: Item) => span(r.id.toString)
        ).withRowHeights(_.height)
      )
    )
    settle()
      .flatMap(_ => frames())
      .map { _ =>
        val heights = m.queryAll(".uni-list__row").map(_.asInstanceOf[dom.HTMLElement].offsetHeight)
        heights shouldBe rows.map(_.height) ++ rows.map(_.height)
        val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
        val header = m.get(".uni-table__header").asInstanceOf[dom.HTMLElement].offsetHeight
        // The first five rows are 180px tall
        table.clientHeight shouldBe header + 180
        // The tree keeps its indent
        m.get(".uni-tree .uni-list__row")
          .getAttribute("style")
          .contains("--uni-tree-level") shouldBe true
      }
  }

end RowHeightTest
