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

/**
  * [[DataTable.withGridStyle]]: cell lines, a shaded header, and columns as wide as their content.
  */
class GridStyleTest extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private case class Item(id: Int, text: String)

  private val columns = Seq(
    Column[Item]("id", "Id", cell = r => span(r.id.toString)).sortBy(_.id).alignEnd,
    Column[Item]("text", "Text", cell = r => span(r.text)).sortBy(_.text),
    Column[Item]("fixed", "Fixed", cell = r => span(r.text)).withWidth("50px")
  )

  private def cells(row: dom.Element): Seq[dom.HTMLElement] = row
    .children
    .toSeq
    .map(_.asInstanceOf[dom.HTMLElement])

  private def widths(row: dom.Element): Seq[Int] = cells(row).map(_.offsetWidth.toInt)

  // Every rendered row and the header have the same widths, and no cell of a content column is cut
  private def checkAligned(m: Mounted): Seq[Int] =
    val header = widths(m.get(".uni-table__header-row"))
    m.queryAll(".uni-list__row")
      .foreach { r =>
        widths(r) shouldBe header
        cells(r).take(2).foreach(c => (c.scrollWidth <= c.clientWidth) shouldBe true)
      }
    header

  test("grid columns are as wide as their content and line up with the header") {
    val rows = Rx.variable(Seq(Item(1, "short"), Item(2, "a much longer text than the others")))
    val m    = mount(
      div(
        styleAttr -> "width: 900px",
        DataTable(rows, key = _.id, columns = columns).withGridStyle()
      )
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      val before = checkAligned(m)
      before(2) shouldBe 50
      (before(1) > 3 * before(0)) shouldBe true
      // The box ends at the last column
      table.clientWidth shouldBe before.sum
      // A sort keeps the widths
      fireEvent.click(m.queryAll(".uni-table__sort").last)
      checkAligned(m) shouldBe before
      // Lines between the cells, but not after the last one
      cells(m.get(".uni-list__row")).map(c =>
        dom.window.getComputedStyle(c).getPropertyValue("border-right-width")
      ) shouldBe Seq("1px", "1px", "0px")
    }
  }

  test("grid columns start over for other rows and stop at a widest one") {
    val rows = Rx.variable(Seq(Item(1, "a much longer text than the others"), Item(2, "short")))
    val m    = mount(
      div(
        styleAttr -> "width: 900px",
        DataTable(rows, key = _.id, columns = columns).withGridStyle()
      )
    )
    settle()
      .flatMap { _ =>
        val wide = checkAligned(m)
        rows := Seq(Item(2, "short"), Item(3, "x"))
        settle().map { _ =>
          val narrow = checkAligned(m)
          (narrow(1) < wide(1)) shouldBe true
        }
      }
      .flatMap { _ =>
        rows := Seq(Item(1, "long " * 200))
        settle().map(_ => widths(m.get(".uni-list__row")).apply(1) shouldBe 400)
      }
  }

  test("a grid column grows for a wider row that scrolls into view, and not back") {
    val rows = (1 to 500).map(i =>
      Item(
        i,
        if i == 300 then
          "the widest text of all rows"
        else
          "x"
      )
    )
    val m = mount(
      div(
        styleAttr -> "width: 900px",
        DataTable(Rx.const(rows), key = _.id, columns = columns).withGridStyle()(
          styleAttr += "height: 200px"
        )
      )
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]

    def scrollTo(top: Double): Rx[Seq[Int]] =
      table.scrollTop = top
      fireEvent.dispatch(table, dom.Event("scroll"))
      settle().map(_ => checkAligned(m))
    settle()
      .map(_ => checkAligned(m))
      .flatMap { start =>
        scrollTo(299 * 32).flatMap { grown =>
          (grown(1) > start(1)) shouldBe true
          table.scrollTop shouldBe 299 * 32
          scrollTo(0).map(_ shouldBe grown)
        }
      }
  }

  test("a grid in a ScrollArea keeps its sideways position while columns are measured") {
    val rows = Rx.variable((1 to 200).map(i => Item(i, s"some text of row ${i} " * 2)))
    val m    = mount(
      div(
        styleAttr -> "width: 200px",
        ScrollArea(
          DataTable(rows, key = _.id, columns = columns).withGridStyle()(
            styleAttr += "height: 200px"
          )
        )
      )
    )
    val view  = m.get(".uni-scroll-area__view").asInstanceOf[dom.HTMLElement]
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().flatMap { _ =>
      (table.offsetWidth > 200) shouldBe true
      view.scrollLeft = 10000
      val end = view.scrollLeft
      (end > 0) shouldBe true
      table.scrollTop = 1000
      fireEvent.dispatch(table, dom.Event("scroll"))
      settle().map { _ =>
        checkAligned(m)
        (view.scrollLeft >= end) shouldBe true
      }
    }
  }

  private def frames(): Rx[Unit] =
    val p = scala.concurrent.Promise[Unit]()
    dom.window.requestAnimationFrame(_ => dom.window.requestAnimationFrame(_ => p.success(())))
    Rx.future(p.future)(using scala.concurrent.ExecutionContext.parasitic)

  test("a grid that was hidden measures its columns when it shows") {
    val shown = Rx.variable(false)
    val m     = mount(
      div(
        styleAttr ->
          shown.map(
            if _ then
              "width: 900px"
            else
              "display: none"
          ),
        DataTable(Rx.const(Seq(Item(1, "a text that is not short"))), key = _.id, columns = columns)
          .withGridStyle()
      )
    )
    settle().flatMap { _ =>
      shown := true
      frames()
        .flatMap(_ => frames())
        .map { _ =>
          (checkAligned(m).apply(1) > 100) shouldBe true
        }
    }
  }

  test("a grid column grows when a cell shows other content") {
    val status = Rx.variable("ok")
    val m      = mount(
      div(
        styleAttr -> "width: 900px",
        DataTable(
          Rx.const(Seq(Item(1, "a"))),
          key = _.id,
          columns = Seq(
            Column[Item]("id", "Id", cell = r => span(r.id.toString)),
            Column[Item]("status", "S", cell = _ => span(status))
          )
        ).withGridStyle()
      )
    )
    settle().flatMap { _ =>
      val before = checkAligned(m)
      status := "failed after a timeout"
      settle().map { _ =>
        (checkAligned(m).apply(1) > before(1) + 50) shouldBe true
      }
    }
  }

  test("an empty grid fits its header") {
    val m = mount(
      DataTable(Rx.const(Seq.empty[Item]), key = _.id, columns = columns).withGridStyle()
    )
    settle().map { _ =>
      val w = widths(m.get(".uni-table__header-row"))
      (w(0) > 0 && w(0) < 100) shouldBe true
    }
  }

end GridStyleTest
