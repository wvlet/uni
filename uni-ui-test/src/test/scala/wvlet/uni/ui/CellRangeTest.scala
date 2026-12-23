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
import wvlet.uni.dom.all.span
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.{Rx, RxVar}

import scala.language.implicitConversions

/** Rectangles of cells in a [[DataTable]] with [[DataTable.withSelectedCells]]. */
class CellRangeTest extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private def activeRow(list: dom.Element): Option[dom.Element] = Option(
    list.getAttribute("aria-activedescendant")
  ).flatMap(id => Option(dom.document.getElementById(id)))

  // A 4 x 3 table with cells "1a" to "4c"
  private def grid(ranges: RxVar[Option[CellRange[Int]]]): DataTable[Int, Int] = DataTable(
    Rx.const(1 to 4),
    key = (i: Int) => i,
    columns = Seq("a", "b", "c").map(c =>
      Column[Int](c, c.toUpperCase, cell = i => span(s"${i}${c}")).sortBy(identity)
    )
  ).withSelectedCells(ranges)

  private def selectedCells(m: Mounted): Seq[String] = m
    .queryAll(".uni-table__cell[aria-selected='true']")
    .map(_.textContent)

  test("Shift with a move extends a rectangle of cells") {
    val ranges = Rx.variable(Option.empty[CellRange[Int]])
    val keys   = scala.collection.mutable.ArrayBuffer.empty[String]
    val m      = mount(grid(ranges).onChange(d => keys += d.key))
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]

    def shift(key: String, ctrl: Boolean = false): Unit = fireEvent.keyDown(
      table,
      key,
      shiftKey = true,
      ctrlKey = ctrl
    )
    settle().map { _ =>
      table.getAttribute("aria-multiselectable") shouldBe "true"
      table.focus()
      fireEvent.keyDown(table, "ArrowRight")
      // No selection yet: the range starts at the active cell
      shift("ArrowRight")
      shift("ArrowDown")
      selectedCells(m) shouldBe Seq("1b", "1c", "2b", "2c")
      activeRow(table).map(_.textContent) shouldBe Some("2c")
      ranges.get.map(r => (r.anchor, r.focus, r.rows, r.columns)) shouldBe
        Some((CellKey(1, "b"), CellKey(2, "c"), Seq(1, 2), Seq("b", "c")))
      // Across the anchor and back
      shift("Home")
      selectedCells(m) shouldBe Seq("1a", "1b", "2a", "2b")
      shift("End", ctrl = true)
      selectedCells(m) shouldBe Seq("1b", "1c", "2b", "2c", "3b", "3c", "4b", "4c")
      shift("ArrowDown")
      selectedCells(m).size shouldBe 8
      // A move without Shift keeps the range, and the next Shift starts a new one
      fireEvent.keyDown(table, "ArrowUp")
      selectedCells(m).size shouldBe 8
      shift("ArrowLeft")
      selectedCells(m) shouldBe Seq("3b", "3c")
      shift("PageUp")
      selectedCells(m) shouldBe Seq("1b", "1c", "2b", "2c", "3b", "3c")
      fireEvent.keyDown(table, "Enter")
      selectedCells(m) shouldBe Seq("1b")
      fireEvent.keyDown(table, "a", ctrlKey = true)
      selectedCells(m).size shouldBe 12
      fireEvent.keyDown(table, "Escape")
      ranges.get shouldBe None
      keys.distinct shouldBe Seq("selectedCells")
    }
  }

  test("Shift+click selects the rectangle between two cells, which a sort keeps") {
    val ranges = Rx.variable(Option.empty[CellRange[Int]])
    var chosen = Seq.empty[Int]
    val m      = mount(grid(ranges).onSelect(i => chosen :+= i))
    settle().map { _ =>
      fireEvent.click(m.getByText("3b"))
      chosen shouldBe Seq(3)
      fireEvent.click(m.getByText("2a"), shiftKey = true)
      selectedCells(m) shouldBe Seq("2a", "2b", "3a", "3b")
      // The anchor stays for the next one
      fireEvent.click(m.getByText("4c"), shiftKey = true)
      selectedCells(m) shouldBe Seq("3b", "3c", "4b", "4c")
      chosen shouldBe Seq(3)
      val sort = m.queryAll(".uni-table__sort").head
      fireEvent.click(sort)
      fireEvent.click(sort)
      selectedCells(m) shouldBe Seq("4b", "4c", "3b", "3c")
      fireEvent.click(m.getByText("1a"))
      selectedCells(m) shouldBe Seq("1a")
    }
  }

  test("a range keeps its anchor from the header, after a refused change, and past a hidden one") {
    val ranges = Rx.variable(Option.empty[CellRange[Int]])
    val rows   = Rx.variable((1 to 6).toSeq)
    val m      = mount(
      DataTable(
        rows,
        key = (i: Int) => i,
        columns = Seq("a", "b").map(c => Column[Int](c, c, cell = i => span(s"${i}${c}")))
      ).withSelectedCells(ranges)
        .onChange { d =>
          // At most three rows
          d.value match
            case Some(r: CellRange[?]) if r.rows.size > 3 =>
              d.cancel()
            case _ =>
        }
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      fireEvent.click(m.getByText("1a"))
      fireEvent.click(m.queryAll("[role=columnheader]").head)
      fireEvent.click(m.getByText("3a"), shiftKey = true)
      selectedCells(m) shouldBe Seq("1a", "2a", "3a")
      // Refused twice, and not started over
      fireEvent.keyDown(table, "ArrowDown", shiftKey = true)
      fireEvent.keyDown(table, "ArrowDown", shiftKey = true)
      selectedCells(m) shouldBe Seq("1a", "2a", "3a")
      fireEvent.click(m.getByText("2b"), shiftKey = true)
      selectedCells(m) shouldBe Seq("1a", "1b", "2a", "2b")
      // A filter hides the anchor: the range starts at the active cell
      rows := (2 to 6)
      fireEvent.keyDown(table, "ArrowDown", shiftKey = true)
      selectedCells(m) shouldBe Seq("2b", "3b")
    }
  }

  test("a canceled range change keeps the selection") {
    val start  = CellRange.cell(CellKey(1, "a"))
    val ranges = Rx.variable(Option(start))
    val m      = mount(grid(ranges).onChange(_.cancel()))
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      fireEvent.keyDown(table, "ArrowDown", shiftKey = true)
      fireEvent.keyDown(table, "Escape")
      ranges.get shouldBe Some(start)
    }
  }

end CellRangeTest
