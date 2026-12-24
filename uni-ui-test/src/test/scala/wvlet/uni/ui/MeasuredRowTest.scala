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
import wvlet.uni.rx.{Rx, RxVar}
import wvlet.uni.ui.base.RowLayout

import scala.language.implicitConversions
import scala.scalajs.js

/** Collections that measure the heights of their rows. */
class MeasuredRowTest extends DetachedWindowSupport:

  private case class Note(id: Int, words: Int):
    def text: String = s"#${id}" + " word" * words

  // One to about eight lines in a 200px wide list
  private def notes(n: Int): Seq[Note] = (0 until n).map(i => Note(i, 1 + (i * 7) % 31))

  private def noteList(rows: Rx[Seq[Note]]): VirtualList[Note, Int] = VirtualList(
    rows,
    rowHeight = 24,
    key = _.id,
    render = (r: Note) => span(r.text)
  ).withMeasuredRowHeights()

  private val box = "height: 240px; width: 200px; line-height: 17.5px"

  private def frames(): Rx[Unit] =
    val p = scala.concurrent.Promise[Unit]()
    dom.window.requestAnimationFrame(_ => dom.window.requestAnimationFrame(_ => p.success(())))
    Rx.future(p.future)(using scala.concurrent.ExecutionContext.parasitic)

  private def html(e: dom.Element): dom.HTMLElement = e.asInstanceOf[dom.HTMLElement]

  private def scrollTo(list: dom.HTMLElement, top: Double): Unit =
    list.scrollTop = top
    fireEvent.dispatch(list, dom.Event("scroll"))

  private def rowsOf(list: dom.Element): Seq[dom.HTMLElement] = list
    .querySelectorAll(".uni-list__row")
    .toSeq
    .map(html)

  // A row's id and where it is in the list's box, for the rows in view
  private def inView(list: dom.HTMLElement): Seq[(String, Double)] =
    val box = list.getBoundingClientRect()
    rowsOf(list)
      .map(r => (r, r.getBoundingClientRect()))
      .filter((_, b) => b.bottom > box.top + 1 && b.top < box.bottom - 1)
      .map((r, b) => (r.textContent.takeWhile(_ != ' '), b.top - box.top))

  // Rows fill the view, and the spacer is as tall as the rows and the estimates say
  private def checkFilled(list: dom.HTMLElement): Unit =
    val box  = list.getBoundingClientRect()
    val rows = rowsOf(list).map(_.getBoundingClientRect())
    (rows.head.top <= box.top + 1) shouldBe true
    (rows.last.bottom >= box.top + list.clientHeight - 1) shouldBe true

  // The rows that stayed in view moved by `dy`, give or take the pixel that scrollTop rounds to
  private def checkMoved(
      before: Seq[(String, Double)],
      after: Seq[(String, Double)],
      dy: Double
  ): Unit =
    val now  = after.toMap
    val kept = before.filter((id, _) => now.contains(id))
    kept.nonEmpty shouldBe true
    kept
      .filter((id, y) => math.abs(now(id) - y - dy) > 1.01)
      .map((id, y) => s"${id}: ${y} to ${now(id)}, not by ${dy}") shouldBe Nil

  test("a measured layout agrees with running totals after any corrections") {
    val random  = scala.util.Random(7)
    val heights = Array.fill(203)(random.nextInt(50))
    val m       = RowLayout.Measured(heights.toSeq.map(_.toDouble))
    (0 until 300).foreach { _ =>
      val i = random.nextInt(heights.length)
      heights(i) = random.nextInt(80)
      m.setHeight(i, heights(i))
      val v = RowLayout.Variable(heights.toSeq)
      val n = random.nextInt(heights.length + 1)
      m.top(n) shouldBe v.top(n)
      val y = random.nextInt(9000).toDouble
      m.inView(y, 200) shouldBe v.inView(y, 200)
    }
    RowLayout.Measured(Nil).inView(0, 100) shouldBe (0, 1)
    RowLayout.Measured(Seq(20.0, 40.0, 0.0, 60.0)).inView(500, 100) shouldBe (3, 1)
  }

  test("rows are as tall as their wrapped text, and at least the row height") {
    val m    = mount(noteList(Rx.const(notes(1000)))(styleAttr += box))
    val list = html(m.get(".uni-virtual-list"))
    settle().map { _ =>
      val heights = rowsOf(list).map(_.offsetHeight)
      (heights.min >= 24 && heights.min < 30) shouldBe true
      (heights.max > 80) shouldBe true
      rowsOf(list).forall(r => r.scrollHeight <= r.clientHeight) shouldBe true
      (rowsOf(list).size < 50) shouldBe true
      checkFilled(list)
    }
  }

  test("a row of one line keeps the row height, and withRowHeights estimates the others") {
    val rows = (0 until 100).map(Note(_, 1))
    val m    = mount(
      noteList(Rx.const(rows)).withRowHeights(_ => 100)(styleAttr += "height: 240px; width: 200px")
    )
    val list = html(m.get(".uni-virtual-list"))
    settle().map { _ =>
      val shown = rowsOf(list)
      shown.map(_.offsetHeight).distinct.size shouldBe 1
      (shown.head.offsetHeight < 40) shouldBe true
      list.scrollHeight.toDouble shouldBe
        math
          .round(shown.map(_.getBoundingClientRect().height).sum + 100 * (100 - shown.size))
          .toDouble
    }
  }

  test("scrolling up and down through new rows moves the rows in view by the scroll only") {
    val m    = mount(noteList(Rx.const(notes(3000)))(styleAttr += box))
    val list = html(m.get(".uni-virtual-list"))
    settle().map { _ =>
      scrollTo(list, 30000)
      checkFilled(list)
      Seq(-90.0, -230.0, 90.0, 230.0).foreach { dy =>
        (0 until 40).foreach { _ =>
          val before = inView(list)
          scrollTo(list, list.scrollTop + dy)
          checkMoved(before, inView(list), -dy)
          checkFilled(list)
        }
      }
    }
  }

  test("Home and End, and keys after them, land on their rows") {
    val m                          = mount(noteList(Rx.const(notes(3000)))(styleAttr += box))
    val list                       = html(m.get(".uni-virtual-list"))
    def active: dom.HTMLElement    = html(m.get("[data-active=true]"))
    def checkActive(id: Int): Unit =
      active.textContent.takeWhile(_ != ' ') shouldBe s"#${id}"
      active.getAttribute("aria-posinset") shouldBe (id + 1).toString
      active.getAttribute("aria-setsize") shouldBe "3000"
      list.getAttribute("aria-activedescendant") shouldBe active.id
      val (a, b) = (active.getBoundingClientRect(), list.getBoundingClientRect())
      (a.top >= b.top - 1) shouldBe true
      (a.bottom <= b.bottom + 1) shouldBe true
    settle().map { _ =>
      list.focus()
      fireEvent.keyDown(list, "End")
      checkActive(2999)
      (list.scrollTop + list.clientHeight >= list.scrollHeight - 1) shouldBe true
      (1 to 30).foreach { i =>
        fireEvent.keyDown(list, "ArrowUp")
        checkActive(2999 - i)
      }
      fireEvent.keyDown(list, "Home")
      checkActive(0)
      list.scrollTop shouldBe 0.0
      fireEvent.keyDown(list, "End")
      checkActive(2999)
    }
  }

  test("PageDown and PageUp skip no row") {
    // The estimate is far too small, so that counting with it would jump over rows
    val rows = (0 until 500).map(i => Note(i, 40))
    val m    = mount(
      VirtualList(Rx.const(rows), rowHeight = 4, key = _.id, render = (r: Note) => span(r.text))
        .withMeasuredRowHeights()(styleAttr += "height: 1400px; width: 200px")
    )
    val list                    = html(m.get(".uni-virtual-list"))
    def active: dom.HTMLElement = html(m.get("[data-active=true]"))
    settle().map { _ =>
      list.focus()
      Seq("PageDown" -> 1, "PageUp" -> -1).foreach { (key, sign) =>
        (1 to 4).foreach { _ =>
          val from = active
          fireEvent.keyDown(list, key)
          from.isConnected shouldBe true
          val moved = sign * (active.getBoundingClientRect().top - from.getBoundingClientRect().top)
          // A page, up to the partly visible row at its end
          val row     = 200
          val atStart = active.getAttribute("aria-posinset") == "1"
          (key, moved, (moved > 1400 - 2 * row || atStart) && moved < 1400 + row) shouldBe
            (key, moved, true)
        }
      }
      active.getAttribute("aria-posinset").toInt < 5 shouldBe true
    }
  }

  test("an edit above the view or in it keeps the row at the top in place") {
    val rows: RxVar[Seq[Note]]          = Rx.variable(notes(1000))
    val m                               = mount(noteList(rows)(styleAttr += box))
    val list                            = html(m.get(".uni-virtual-list"))
    def edit(id: Int, words: Int): Unit = rows.update(
      _.map(r =>
        if r.id == id then
          r.copy(words = words)
        else
          r
      )
    )
    settle().flatMap { _ =>
      scrollTo(list, 5000)
      val before = inView(list)
      val top    = before.head._1.drop(1).toInt
      edit(top - 2, 90)
      settle().flatMap { _ =>
        checkMoved(before, inView(list), 0)
        edit(top - 2, 1)
        settle().flatMap { _ =>
          checkMoved(before, inView(list), 0)
          edit(top + 1, 90)
          settle().map { _ =>
            inView(list).take(2).zip(before).foreach((a, b) => checkMoved(Seq(b), Seq(a), 0))
            checkFilled(list)
          }
        }
      }
    }
  }

  test("a row that changes its own height, a new width, and a new font keep the top row in place") {
    val extra = Rx.variable(0)
    val m     = mount(
      VirtualList(
        Rx.const(notes(1000)),
        rowHeight = 24,
        key = _.id,
        render =
          (r: Note) =>
            div(r.text, extra.map(h => div(styleAttr -> s"height: ${h * (1 + r.id % 3)}px")))
      ).withMeasuredRowHeights()(styleAttr += box)
    )
    val list                                   = html(m.get(".uni-virtual-list"))
    var errors                                 = Seq.empty[String]
    val onError: js.Function1[dom.Event, Unit] =
      e => errors :+= e.asInstanceOf[js.Dynamic].message.toString
    dom.window.addEventListener("error", onError)
    def topStays(change: => Unit): Rx[Unit] =
      // The row at the top edge stays, however much of it was scrolled past
      val before = inView(list).head
      change
      frames().map { _ =>
        val (id, y) = before
        inView(list).toMap.get(id).exists(now => math.abs(now - y) <= 1.01) shouldBe true
        checkFilled(list)
      }
    settle()
      .flatMap { _ =>
        scrollTo(list, 8000)
        // Scroll so that a row starts at the top edge
        scrollTo(list, list.scrollTop + inView(list)(1)._2)
        frames()
      }
      .flatMap(_ => topStays(extra := 15))
      .flatMap(_ => topStays(list.style.width = "420px"))
      .flatMap(_ => topStays(list.style.width = "150px"))
      .flatMap(_ => topStays(list.style.fontSize = "18px"))
      .flatMap(_ => topStays(extra := 0))
      .map { _ =>
        dom.window.removeEventListener("error", onError)
        errors shouldBe Nil
      }
  }

  test("a top row that gets shorter than its hidden part leaves the next rows in place") {
    val tall = Rx.variable(true)
    val m    = mount(
      VirtualList(
        Rx.const((0 until 200).toSeq),
        rowHeight = 24,
        key = identity,
        render =
          (i: Int) =>
            div(
              s"#${i} ",
              tall.map(t =>
                div(
                  styleAttr ->
                    s"height: ${
                        if t && i == 20 then
                          300
                        else
                          20
                      }px"
                )
              )
            )
      ).withMeasuredRowHeights()(styleAttr += box)
    )
    val list = html(m.get(".uni-virtual-list"))
    settle()
      .flatMap { _ =>
        list.focus()
        (0 to 20).foreach(_ => fireEvent.keyDown(list, "ArrowDown"))
        scrollTo(list, list.scrollTop + inView(list).find(_._1 == "#20").get._2 + 280)
        inView(list).head._1 shouldBe "#20"
        tall := false
        frames()
      }
      .map { _ =>
        val (id, y) = inView(list).head
        id shouldBe "#21"
        (math.abs(y) <= 1) shouldBe true
      }
  }

  test("new rows above a list at its top show, and a hidden list measures once it shows") {
    val rows: RxVar[Seq[Note]] = Rx.variable(notes(100))
    val m                      = mount(
      div(cls -> "holder", styleAttr -> "display: none", noteList(rows)(styleAttr += box))
    )
    val list = html(m.get(".uni-virtual-list"))
    settle()
      .flatMap { _ =>
        html(m.get(".holder")).style.display = "block"
        frames()
      }
      .flatMap { _ =>
        (rowsOf(list).map(_.offsetHeight).max > 80) shouldBe true
        checkFilled(list)
        rows.update(Note(1000, 60) +: _)
        settle()
      }
      .map { _ =>
        list.scrollTop shouldBe 0.0
        inView(list).head shouldBe ("#1000", 0.0)
        rows.update(_.take(3))
      }
      .flatMap(_ => settle())
      .map { _ =>
        rowsOf(list).size shouldBe 3
        rows := Nil
      }
      .flatMap(_ => settle())
      .map(_ => rowsOf(list).size shouldBe 0)
  }

  test("a table measures its rows, with its keys and row numbers in order") {
    val sort = Rx.variable(Option.empty[SortBy])
    val m    = mount(
      DataTable(
        Rx.const(notes(2000)),
        key = _.id,
        columns = Seq(
          Column[Note]("id", "Id", cell = r => span(s"#${r.id} ")).sortBy(_.id).withWidth("60px"),
          Column[Note]("text", "Text", cell = r => span(r.text))
        )
      ).withSort(sort).withMeasuredRowHeights()(styleAttr += "height: 300px; width: 260px")
    )
    val table                   = html(m.get(".uni-table"))
    def active: dom.HTMLElement = html(m.get(".uni-table__cell[data-active=true]"))
    def key(k: String, ctrl: Boolean = false): Unit = fireEvent.keyDown(table, k, ctrlKey = ctrl)
    settle().map { _ =>
      (rowsOf(table).map(_.offsetHeight).max > 80) shouldBe true
      rowsOf(table).foreach { r =>
        r.querySelectorAll(".uni-table__cell")
          .toSeq
          .forall(c => c.scrollHeight <= c.clientHeight) shouldBe true
      }
      table.focus()
      key("End", ctrl = true)
      active.textContent.takeWhile(_ != ' ') shouldBe "#1999"
      active.closest(".uni-list__row").getAttribute("aria-rowindex") shouldBe "2001"
      table.getAttribute("aria-rowcount") shouldBe "2001"
      (active.getBoundingClientRect().bottom <= table.getBoundingClientRect().bottom + 1) shouldBe
        true
      (1 to 20).foreach(_ => key("ArrowUp"))
      active.closest(".uni-list__row").getAttribute("aria-rowindex") shouldBe "1981"
      val header = m.get(".uni-table__header").getBoundingClientRect()
      (active.getBoundingClientRect().top >= header.bottom - 1) shouldBe true
      key("Home", ctrl = true)
      table.scrollTop shouldBe 0.0
      sort := Some(SortBy("id", SortDirection.Descending))
      rowsOf(table).head.getAttribute("aria-rowindex") shouldBe "2"
      rowsOf(table).head.textContent shouldContain "#1999"
    }
  }

  test("an auto height takes the measured rows, and a grid style wraps at its widest column") {
    val rows = Seq(Note(0, 200), Note(1, 1), Note(2, 100))
    val m    = mount(
      DataTable(
        Rx.const(rows),
        key = _.id,
        columns = Seq(Column[Note]("text", "Text", cell = r => span(r.text)))
      ).withGridStyle().withAutoHeight(maxRows = 5).withMeasuredRowHeights()
    )
    val table = html(m.get(".uni-table"))
    settle()
      .flatMap(_ => frames())
      .flatMap(_ => frames())
      .map { _ =>
        rowsOf(table).head.querySelector(".uni-table__cell").getBoundingClientRect().width shouldBe
          400.0
        (rowsOf(table).head.offsetHeight > 60) shouldBe true
        val header = html(m.get(".uni-table__header")).getBoundingClientRect().height
        val rows   = rowsOf(table).map(_.getBoundingClientRect().height).sum
        table.clientHeight.toDouble shouldBe math.ceil(header + rows)
      }
  }

  test("a tree measures its rows and keeps the others in place as one opens") {
    case class Topic(id: Int, words: Int, children: Seq[Topic] = Nil)
    val topics = (0 until 300).map(i =>
      Topic(i, 1 + i * 7 % 31, (1 to 4).map(c => Topic(i * 1000 + 1000 + c, c * 9)))
    )
    val expanded = Rx.variable(Set.empty[Int])
    val m        = mount(
      Tree(
        Rx.const(topics),
        children = (_: Topic).children,
        key = (_: Topic).id,
        render = (t: Topic) => span(s"#${t.id}" + " word" * t.words)
      ).withExpanded(expanded).withMeasuredRowHeights()(styleAttr += box)
    )
    val tree = html(m.get(".uni-tree"))
    settle().flatMap { _ =>
      (rowsOf(tree).map(_.offsetHeight).max > 80) shouldBe true
      tree.focus()
      fireEvent.keyDown(tree, "End")
      m.get("[data-active=true]").textContent.takeWhile(_ != ' ') shouldBe "#299"
      scrollTo(tree, 4000)
      val before = inView(tree)
      expanded := Set(before(1)._1.drop(1).toInt)
      settle().map { _ =>
        checkMoved(before.take(2), inView(tree), 0)
        checkFilled(tree)
        val child = rowsOf(tree).find(_.getAttribute("aria-level") == "2").get
        (child.scrollHeight <= child.clientHeight) shouldBe true
      }
    }
  }

  test("a row moved to the other end with Alt+End and Alt+Home stays in view") {
    val rows: RxVar[Seq[Note]] = Rx.variable(notes(1000))
    val m                      = mount(noteList(rows).withReorder(rows)(styleAttr += box))
    val list                   = html(m.get(".uni-virtual-list"))
    settle().map { _ =>
      list.focus()
      Seq("End" -> 999, "Home" -> 0).foreach { (key, at) =>
        fireEvent.keyDown(list, key, altKey = true)
        rows.get(at).id shouldBe 0
        val row = m.get("[data-active=true]").getBoundingClientRect()
        val box = list.getBoundingClientRect()
        (row.top >= box.top - 1 && row.bottom <= box.bottom + 1) shouldBe true
        checkFilled(list)
      }
    }
  }

  test("a page key keeps the nodes of the rows in view") {
    val m    = mount(noteList(Rx.const(notes(500)))(styleAttr += "height: 900px; width: 200px"))
    val list = html(m.get(".uni-virtual-list"))
    settle().map { _ =>
      list.focus()
      val shown = inView(list).size
      val rows  = rowsOf(list).take(shown)
      fireEvent.keyDown(list, "PageUp")
      rows.forall(_.isConnected) shouldBe true
      (1 until shown - 1).foreach(_ => fireEvent.keyDown(list, "ArrowDown"))
      val now = rowsOf(list).filter(r =>
        r.getBoundingClientRect().top >= m.get("[data-active=true]").getBoundingClientRect().top
      )
      fireEvent.keyDown(list, "PageDown")
      now.head.isConnected shouldBe true
    }
  }

  test("a sliver of the row above the view does not hold the view") {
    val extra = Rx.variable(0)
    val m     = mount(
      VirtualList(
        Rx.const((0 until 200).toSeq),
        rowHeight = 24,
        key = identity,
        render =
          (i: Int) =>
            div(
              s"#${i} ",
              extra.map(h =>
                div(
                  styleAttr ->
                    s"height: ${
                        if i == 49 then
                          20.4 + h
                        else
                          20
                      }px"
                )
              )
            )
      ).withMeasuredRowHeights()(styleAttr += box)
    )
    val list = html(m.get(".uni-virtual-list"))
    settle()
      .flatMap { _ =>
        list.focus()
        (0 to 80).foreach(_ => fireEvent.keyDown(list, "ArrowDown"))
        (0 to 30).foreach(_ => fireEvent.keyDown(list, "ArrowUp"))
        val top = inView(list).find(_._1 == "#50").get._2
        (top >= 0 && top < 1) shouldBe true
        extra := 40
        frames()
      }
      .map { _ =>
        (math.abs(inView(list).find(_._1 == "#50").get._2) <= 1) shouldBe true
      }
  }

  test("rows that grow a list with a max-height raise no observer loop error") {
    val extra = Rx.variable(0)
    val m     = mount(
      VirtualList(
        Rx.const((0 until 5).toSeq),
        rowHeight = 24,
        key = identity,
        render = (i: Int) => div(s"#${i} ", extra.map(h => div(styleAttr -> s"height: ${h}px")))
      ).withMeasuredRowHeights()(styleAttr += "max-height: 400px; width: 200px")
    )
    val list = html(m.get(".uni-virtual-list"))
    settle()
      .flatMap(_ => frames())
      .flatMap { _ =>
        // An uncaught loop error ends the test run
        extra := 30
        frames()
      }
      .flatMap { _ =>
        list.clientHeight.toDouble shouldBe
          math.round(rowsOf(list).map(_.getBoundingClientRect().height).sum).toDouble
        extra := 200
        frames()
      }
      .map { _ =>
        list.clientHeight shouldBe 400
        (list.scrollHeight > 1000) shouldBe true
      }
  }

  test("a list with fixed heights inside a measured row keeps them") {
    val m = mount(
      DataTable(
        Rx.const(notes(3)),
        key = _.id,
        columns = Seq(
          Column[Note](
            "rows",
            "Rows",
            cell =
              n =>
                VirtualList(
                  Rx.const((0 until 50).toSeq),
                  rowHeight = 24,
                  key = identity,
                  render = i => span(s"Inner ${i}" + " word" * 40)
                )(styleAttr += "height: 100px; width: 200px")
          )
        )
      ).withMeasuredRowHeights()(styleAttr += "height: 400px; width: 260px")
    )
    settle().map { _ =>
      rowsOf(m.get(".uni-virtual-list")).map(_.offsetHeight).distinct shouldBe Seq(24.0)
    }
  }

  test("rows are measured in a detached window") {
    detached(noteList(Rx.const(notes(1000)))(styleAttr += box)) { w =>
      val list = find(w, ".uni-virtual-list")
      settle().flatMap { _ =>
        list.focus()
        keyDown(w, list, "End")
        list.scrollTop = list.scrollTop - 500
        list.dispatchEvent(event(w, "Event", "scroll", js.Dynamic.literal()))
        val top = list.scrollTop + inView(list)(1)._2
        list.scrollTop = top
        list.dispatchEvent(event(w, "Event", "scroll", js.Dynamic.literal()))
        val before = inView(list).head
        val height = rowsOf(list).map(_.offsetHeight).sum
        list.style.width = "300px"
        eventually("the new width") {
          rowsOf(list).map(_.offsetHeight).sum != height &&
          inView(list).toMap.get(before._1).exists(y => math.abs(y - before._2) <= 1.01)
        }
      }
    }
  }

end MeasuredRowTest
