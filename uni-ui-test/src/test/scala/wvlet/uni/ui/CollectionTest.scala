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
import wvlet.uni.dom.all.{button as htmlButton, div, input, span, styleAttr}
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.{Rx, RxVar}
import wvlet.uni.ui.base.Reorder

import scala.language.implicitConversions

class CollectionTest extends DomTestSupport:

  // Windowing needs the list to scroll inside its own box, which uni-ui.css sets up
  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private def active: dom.Element = dom.document.activeElement

  private def find(selector: String): Option[dom.HTMLElement] = Option(
    dom.document.querySelector(selector)
  ).map(_.asInstanceOf[dom.HTMLElement])

  private def rowTexts(m: Mounted): Seq[String] = m.queryAll(".uni-list__row").map(_.textContent)

  private def activeRow(list: dom.Element): Option[dom.Element] = Option(
    list.getAttribute("aria-activedescendant")
  ).flatMap(id => Option(dom.document.getElementById(id)))

  private def scrollTo(list: dom.HTMLElement, top: Double): Unit =
    list.scrollTop = top
    fireEvent.dispatch(list, dom.Event("scroll"))

  test("a virtual list renders only the rows in view and follows scrolling") {
    val items = Rx.variable(
      (
        1 to 1000
      ).toSeq
    )
    val m = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
        .withLabel("Numbers")(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.getAttribute("role") shouldBe "listbox"
      list.getAttribute("aria-label") shouldBe "Numbers"
      m.get(".uni-list__spacer").asInstanceOf[dom.HTMLElement].style.height shouldBe "20000px"
      val first = rowTexts(m)
      first.head shouldBe "Item 1"
      // 11 rows fit in 200px, plus 8 rows of overscan below
      first.size shouldBe 19
      m.get(".uni-list__row").getAttribute("aria-posinset") shouldBe "1"
      m.get(".uni-list__row").getAttribute("aria-setsize") shouldBe "1000"

      scrollTo(list, 2000)
      val later = rowTexts(m)
      later.contains("Item 1") shouldBe false
      later.contains("Item 101") shouldBe true
      (
        later.size <= 27
      ) shouldBe true
    }
  }

  test("a virtual list keeps a row's node while the list changes around it") {
    val items = Rx.variable(Seq(1, 2, 3))
    val m     = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))(
        styleAttr += "height: 200px"
      )
    )
    settle().map { _ =>
      val two = m.getByText("Item 2")
      items := Seq(0, 1, 2, 3)
      rowTexts(m) shouldBe Seq("Item 0", "Item 1", "Item 2", "Item 3")
      (
        m.getByText("Item 2") eq two
      ) shouldBe true
    }
  }

  test("keys move the highlight in a virtual list, scroll it into view, and select") {
    val selected = Rx.variable(Option.empty[Int])
    var chosen   = Seq.empty[Int]
    val m        = mount(
      VirtualList(
        Rx.const(
          (
            1 to 100
          ).toSeq
        ),
        rowHeight = 20,
        key = identity,
        render = i => span(s"Item ${i}")
      ).withSelected(selected).onSelect(i => chosen :+= i)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      activeRow(list).map(_.textContent) shouldBe Some("Item 1")
      fireEvent.keyDown(list, "ArrowDown")
      activeRow(list).map(_.textContent) shouldBe Some("Item 2")
      fireEvent.keyDown(list, "End")
      activeRow(list).map(_.textContent) shouldBe Some("Item 100")
      activeRow(list).map(_.getAttribute("data-active")) shouldBe Some("true")
      (
        list.scrollTop >= 1800
      ) shouldBe true
      fireEvent.keyDown(list, "Enter")
      selected.get shouldBe Some(100)
      chosen shouldBe Seq(100)
      activeRow(list).map(_.getAttribute("aria-selected")) shouldBe Some("true")
      fireEvent.click(m.getByText("Item 99"))
      selected.get shouldBe Some(99)
    }
  }

  test("a multi-select virtual list selects with clicks and modifier keys") {
    val keys    = Rx.variable(Set.empty[Int])
    val single  = Rx.variable(Option.empty[Int])
    var chosen  = Seq.empty[Int]
    var reasons = Seq.empty[ChangeReason]
    val m       = mount(
      VirtualList(
        Rx.const(
          (
            1 to 5
          ).toSeq
        ),
        rowHeight = 20,
        key = identity,
        render = i => span(s"Item ${i}")
      ).withSelected(single)
        .withMultiSelect(keys)
        .onSelect(i => chosen :+= i)
        .onChange(d => reasons :+= d.reason)
    )
    val list = m.get(".uni-virtual-list")
    settle().map { _ =>
      list.getAttribute("aria-multiselectable") shouldBe "true"
      fireEvent.click(m.getByText("Item 2"))
      keys.get shouldBe Set(2)
      chosen shouldBe Seq(2)
      fireEvent.click(m.getByText("Item 4"), shiftKey = true)
      keys.get shouldBe Set(2, 3, 4)
      fireEvent.click(m.getByText("Item 3"), ctrlKey = true)
      keys.get shouldBe Set(2, 4)
      fireEvent.click(m.getByText("Item 5"), metaKey = true)
      keys.get shouldBe Set(2, 4, 5)
      // Only the plain click runs onSelect, and the single variable is left alone
      chosen shouldBe Seq(2)
      single.get shouldBe None
      reasons.toSet shouldBe Set(ChangeReason.ItemPress)
      m.getByText("Item 4").closest(".uni-list__row").getAttribute("aria-selected") shouldBe "true"
      m.getByText("Item 3").closest(".uni-list__row").getAttribute("aria-selected") shouldBe "false"
    }
  }

  test("keys extend, toggle, select all, and clear a multi-select virtual list") {
    val keys = Rx.variable(Set.empty[Int])
    var veto = false
    val m    = mount(
      VirtualList(
        Rx.const(
          (
            1 to 5
          ).toSeq
        ),
        rowHeight = 20,
        key = identity,
        render = i => span(s"Item ${i}")
      ).withMultiSelect(keys)
        .onChange(d =>
          if veto then
            d.cancel()
        )
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      activeRow(list).map(_.textContent) shouldBe Some("Item 1")
      // Plain arrows move the highlight only
      fireEvent.keyDown(list, "ArrowDown")
      keys.get shouldBe Set.empty
      // Shift+Arrow extends from the row the highlight started on
      fireEvent.keyDown(list, "ArrowDown", shiftKey = true)
      fireEvent.keyDown(list, "ArrowDown", shiftKey = true)
      keys.get shouldBe Set(2, 3, 4)
      activeRow(list).map(_.textContent) shouldBe Some("Item 4")
      fireEvent.keyDown(list, "ArrowUp", shiftKey = true)
      keys.get shouldBe Set(2, 3)
      fireEvent.keyDown(list, "End")
      fireEvent.keyDown(list, " ")
      keys.get shouldBe Set(2, 3, 5)
      fireEvent.keyDown(list, " ")
      keys.get shouldBe Set(2, 3)
      fireEvent.keyDown(list, "a", ctrlKey = true)
      keys.get shouldBe Set(1, 2, 3, 4, 5)
      veto = true
      fireEvent.keyDown(list, "Escape")
      keys.get shouldBe Set(1, 2, 3, 4, 5)
      veto = false
      fireEvent.keyDown(list, "Escape")
      keys.get shouldBe Set.empty
      fireEvent.keyDown(list, "Enter")
      keys.get shouldBe Set(5)
      // After Escape drops the anchor, Shift+click extends from the highlighted row
      fireEvent.keyDown(list, "Escape")
      fireEvent.keyDown(list, "ArrowUp")
      fireEvent.click(m.getByText("Item 2"), shiftKey = true)
      keys.get shouldBe Set(2, 3, 4)
    }
  }

  test("Space inside a typeahead search is part of it in a multi-select list") {
    val keys = Rx.variable(Set.empty[String])
    val m    = mount(
      VirtualList(
        Rx.const(Seq("New Delhi", "Newark", "New York")),
        rowHeight = 20,
        key = identity,
        render = span(_)
      ).withMultiSelect(keys).withTypeahead(identity)
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      Seq("n", "e", "w", " ", "y").foreach(k => fireEvent.keyDown(list, k))
      keys.get shouldBe Set.empty
      activeRow(list).map(_.textContent) shouldBe Some("New York")
      // Space with a modifier is not part of the search
      fireEvent.keyDown(list, "n")
      fireEvent.keyDown(list, " ", ctrlKey = true)
      keys.get.nonEmpty shouldBe true
    }
  }

  test("a virtual list leaves keys from controls inside its rows alone") {
    var chosen = 0
    val m      = mount(
      VirtualList(
        Rx.const(Seq(1, 2)),
        rowHeight = 24,
        key = identity,
        render = i => htmlButton(s"Edit ${i}")
      ).onSelect(_ => chosen += 1)
    )
    settle().map { _ =>
      fireEvent.keyDown(m.getByText("Edit 1"), "Enter")
      chosen shouldBe 0
    }
  }

  private def wait(ms: Int): Rx[Unit] =
    val p = scala.concurrent.Promise[Unit]()
    dom.window.setTimeout(() => p.success(()), ms)
    Rx.future(p.future)(using scala.concurrent.ExecutionContext.parasitic)

  private def center(el: dom.Element): (Double, Double) =
    val r = el.getBoundingClientRect()
    (r.left + r.width / 2, r.top + r.height / 2)

  test("Alt+Arrow keys move the active row of a reorderable list, even far down a long list") {
    val items  = Rx.variable[Seq[Int]](1 to 1000)
    var cancel = false
    val seen   = scala.collection.mutable.ArrayBuffer.empty[ChangeDetails[Any]]
    val m      = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
        .withReorder(items)
        .onChange { d =>
          seen += d
          if cancel then
            d.cancel()
        }(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      fireEvent.keyDown(list, "End")
      activeRow(list).map(_.textContent) shouldBe Some("Item 1000")
      fireEvent.keyDown(list, "Home", altKey = true)
      items.get.take(3) shouldBe Seq(1000, 1, 2)
      seen.last.key shouldBe "order"
      seen.last.reason shouldBe ChangeReason.NavigationKey
      seen.last.source shouldBe ChangeSource.Keyboard
      // The moved row stays active and comes into view
      activeRow(list).map(_.textContent) shouldBe Some("Item 1000")
      list.scrollTop shouldBe 0
      fireEvent.keyDown(list, "ArrowDown", altKey = true)
      items.get.take(3) shouldBe Seq(1, 1000, 2)
      cancel = true
      fireEvent.keyDown(list, "ArrowDown", altKey = true)
      items.get.take(3) shouldBe Seq(1, 1000, 2)
      // Without Alt, the keys still navigate
      fireEvent.keyDown(list, "ArrowDown")
      activeRow(list).map(_.textContent) shouldBe Some("Item 2")
    }
  }

  test("Alt+Arrow in a filtered reorderable list steps past the rows the filter hides") {
    val items = Rx.variable[Seq[Int]](1 to 6)
    // Only odd rows are shown; moves still write the full order
    val m = mount(
      VirtualList(
        items.map(_.filter(_ % 2 == 1)),
        rowHeight = 20,
        key = identity,
        render = i => span(s"Item ${i}")
      ).withReorder(items)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      list.focus()
      activeRow(list).map(_.textContent) shouldBe Some("Item 1")
      fireEvent.keyDown(list, "ArrowDown", altKey = true)
      items.get shouldBe Seq(2, 3, 1, 4, 5, 6)
      activeRow(list).map(_.textContent) shouldBe Some("Item 1")
      fireEvent.keyDown(list, "ArrowDown", altKey = true)
      items.get shouldBe Seq(2, 3, 4, 5, 1, 6)
      // Up lands just above Item 5, the next shown row; hidden 4 stays above
      fireEvent.keyDown(list, "ArrowUp", altKey = true)
      items.get shouldBe Seq(2, 3, 4, 1, 5, 6)
    }
  }

  test("a reorderable multi-select list moves the selected rows together") {
    val items = Rx.variable[Seq[Int]](1 to 6)
    val keys  = Rx.variable(Set.empty[Int])
    val m     = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
        .withMultiSelect(keys)
        .withReorder(items)
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      fireEvent.click(m.getByText("Item 2"))
      fireEvent.click(m.getByText("Item 4"), ctrlKey = true)
      keys.get shouldBe Set(2, 4)
      list.focus()
      fireEvent.keyDown(list, "ArrowDown", altKey = true)
      items.get shouldBe Seq(1, 3, 5, 2, 4, 6)
      find("[data-slot=announcer][aria-live=polite]").map(_.textContent) shouldMatch {
        case Some(t) if t.contains("Moved 2 items to position 4 of 6") =>
      }
    }
  }

  test("dragging a row past the edge of a reorderable list scrolls it and drops below") {
    val items = Rx.variable[Seq[Int]](1 to 200)
    val m     = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
        .withReorder(items)(styleAttr += "height: 200px")
    )
    val list = m.get(".uni-virtual-list").asInstanceOf[dom.HTMLElement]
    settle()
      .flatMap { _ =>
        val row    = m.getByText("Item 1").closest(".uni-list__row")
        val (x, y) = center(row)
        fireEvent.pointerDown(row, clientX = x, clientY = y)
        fireEvent.pointerMove(
          dom.window,
          clientX = x,
          clientY = list.getBoundingClientRect().bottom - 1
        )
        row.getAttribute("data-dragging") shouldBe "true"
        (
          dom.document.activeElement eq list
        ) shouldBe true
        wait(600)
      }
      .map { _ =>
        // Far enough that the dragged row itself has left the rendered window
        (
          list.scrollTop > 300
        ) shouldBe true
        m.queryAll(".uni-list__row").exists(_.textContent == "Item 1") shouldBe false
        fireEvent.pointerUp(
          dom.window,
          clientX = 0,
          clientY = list.getBoundingClientRect().bottom - 1
        )
        (
          items.get.indexOf(1) > 20
        ) shouldBe true
        items.get.sorted shouldBe (1 to 200)
      }
  }

  test("a touch press on a reorderable row without a grip scrolls instead of dragging") {
    val items = Rx.variable[Seq[Int]](1 to 6)
    val m     = mount(
      VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
        .withReorder(items)
    )
    settle().map { _ =>
      val row    = m.getByText("Item 1").closest(".uni-list__row")
      val (x, y) = center(row)
      fireEvent.pointerDown(row, clientX = x, clientY = y, pointerType = "touch")
      fireEvent.pointerMove(dom.window, clientX = x, clientY = y + 50, pointerType = "touch")
      row.getAttribute("data-dragging") shouldBe "false"
      fireEvent.pointerUp(dom.window, clientX = x, clientY = y + 50, pointerType = "touch")
      items.get shouldBe (1 to 6)

      // A mouse still drags from anywhere on the row
      fireEvent.pointerDown(row, clientX = x, clientY = y)
      fireEvent.pointerMove(dom.window, clientX = x, clientY = y + 50)
      row.getAttribute("data-dragging") shouldBe "true"
      fireEvent.pointerUp(dom.window, clientX = x, clientY = y + 50)
      items.get.head shouldBe 2
    }
  }

  test("a touch drag from a row's Reorder.grip moves the row") {
    val items = Rx.variable[Seq[Int]](1 to 6)
    val m     = mount(
      VirtualList(
        items,
        rowHeight = 20,
        key = identity,
        render = i => div(Reorder.grip, span(s"Item ${i}"))
      ).withReorder(items)
    )
    settle().map { _ =>
      val row  = m.getByText("Item 1").closest(".uni-list__row")
      val grip = row.querySelector(".uni-reorder-grip")
      grip.getAttribute("aria-hidden") shouldBe "true"
      dom.window.getComputedStyle(grip).getPropertyValue("touch-action") shouldBe "none"
      val (x, y)  = center(grip)
      val (_, y3) = center(m.getByText("Item 3"))
      fireEvent.pointerDown(grip, clientX = x, clientY = y, pointerType = "touch")
      fireEvent.pointerMove(dom.window, clientX = x, clientY = y3 + 5, pointerType = "touch")
      row.getAttribute("data-dragging") shouldBe "true"
      fireEvent.pointerUp(dom.window, clientX = x, clientY = y3 + 5, pointerType = "touch")
      items.get shouldBe Seq(2, 3, 1, 4, 5, 6)
    }
  }

  test("a reorderable data table moves rows only while it is unsorted") {
    val rows = Rx.variable(calls)
    val sort = Rx.variable(Option(SortBy("millis")))
    val m    = mount(
      DataTable(
        rows,
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f")).sortBy(_.millis),
          Column[Call]("move", "Move", cell = _ => Reorder.grip)
        )
      ).withSort(sort).withReorder(rows)
    )
    val table                                = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def hint(method: String): Option[String] = Option(
      m.getByText(method).closest(".uni-list__row").getAttribute("aria-description")
    )
    def gripShown(method: String): Boolean =
      val grip = m.getByText(method).closest(".uni-list__row").querySelector(".uni-reorder-grip")
      dom.window.getComputedStyle(grip).visibility == "visible"
    settle().map { _ =>
      // Sorted: no move hint, and the grips are hidden
      hint("get") shouldBe None
      gripShown("get") shouldBe false
      table.focus()
      fireEvent.keyDown(table, "ArrowDown", altKey = true)
      rows.get shouldBe calls
      val first  = m.getByText("get").closest(".uni-list__row")
      val (x, y) = center(first)
      fireEvent.pointerDown(first, clientX = x, clientY = y)
      fireEvent.pointerMove(dom.window, clientX = x, clientY = y + 40)
      first.getAttribute("data-dragging") shouldBe "false"
      fireEvent.pointerUp(dom.window, clientX = x, clientY = y + 40)
      rows.get shouldBe calls

      sort := None
      hint("get") shouldMatch {
        case Some(h) if h.contains("Alt+ArrowUp") =>
      }
      gripShown("get") shouldBe true
      // The active row is the first one, "list"
      fireEvent.keyDown(table, "ArrowDown", altKey = true)
      rows.get.map(_.method) shouldBe Seq("send", "list", "get")
    }
  }

  private case class FileNode(name: String, kids: Seq[FileNode] = Seq.empty)

  private val files = Seq(
    FileNode("src", Seq(FileNode("Main.scala"), FileNode("Util.scala"))),
    FileNode("build.sbt")
  )

  test("a tree opens and closes rows with the keyboard and keeps ARIA in step") {
    val expanded = Rx.variable(Set.empty[String])
    val m        = mount(
      Tree(
        Rx.const(files),
        children = (f: FileNode) => f.kids,
        key = _.name,
        render = f => span(f.name)
      ).withLabel("Files").withExpanded(expanded)
    )
    val tree = m.get(".uni-tree").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      tree.getAttribute("role") shouldBe "tree"
      rowTexts(m) shouldBe Seq("src", "build.sbt")
      val src = m.get(".uni-list__row")
      src.getAttribute("role") shouldBe "treeitem"
      src.getAttribute("aria-level") shouldBe "1"
      src.getAttribute("aria-expanded") shouldBe "false"
      m.queryAll(".uni-list__row")(1).hasAttribute("aria-expanded") shouldBe false

      tree.focus()
      fireEvent.keyDown(tree, "ArrowRight")
      expanded.get shouldBe Set("src")
      rowTexts(m) shouldBe Seq("src", "Main.scala", "Util.scala", "build.sbt")
      m.get(".uni-list__row").getAttribute("aria-expanded") shouldBe "true"
      m.queryAll(".uni-list__row")(1).getAttribute("aria-level") shouldBe "2"

      fireEvent.keyDown(tree, "ArrowRight")
      activeRow(tree).map(_.textContent) shouldBe Some("Main.scala")
      fireEvent.keyDown(tree, "ArrowLeft")
      activeRow(tree).map(_.textContent) shouldBe Some("src")
      fireEvent.keyDown(tree, "ArrowLeft")
      expanded.get shouldBe Set.empty
      rowTexts(m) shouldBe Seq("src", "build.sbt")
    }
  }

  test("a click on a tree's chevron toggles the row without selecting it") {
    val selected = Rx.variable(Option.empty[String])
    val m        = mount(
      Tree(
        Rx.const(files),
        children = (f: FileNode) => f.kids,
        key = _.name,
        render = f => span(f.name)
      ).withSelected(selected).withTypeahead(_.name)
    )
    val tree = m.get(".uni-tree").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      fireEvent.click(m.get(".uni-tree__chevron"))
      rowTexts(m).size shouldBe 4
      selected.get shouldBe None
      fireEvent.click(m.getByText("Util.scala"))
      selected.get shouldBe Some("Util.scala")
      fireEvent.dblclick(m.get(".uni-list__row"))
      rowTexts(m) shouldBe Seq("src", "build.sbt")
      tree.focus()
      fireEvent.keyDown(tree, "b")
      activeRow(tree).map(_.textContent) shouldBe Some("build.sbt")
    }
  }

  test("a multi-select tree selects over the visible rows") {
    val expanded = Rx.variable(Set("src"))
    val keys     = Rx.variable(Set.empty[String])
    val single   = Rx.variable(Option.empty[String])
    var chosen   = Seq.empty[String]
    val m        = mount(
      Tree(
        Rx.const(files),
        children = (f: FileNode) => f.kids,
        key = _.name,
        render = f => span(f.name)
      ).withExpanded(expanded)
        .withSelected(single)
        .withMultiSelect(keys)
        .onSelect(f => chosen :+= f.name)
    )
    val tree = m.get(".uni-tree").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      tree.getAttribute("aria-multiselectable") shouldBe "true"
      fireEvent.click(m.getByText("Main.scala"))
      fireEvent.click(m.getByText("build.sbt"), shiftKey = true)
      keys.get shouldBe Set("Main.scala", "Util.scala", "build.sbt")
      fireEvent.click(m.getByText("Util.scala"), metaKey = true)
      keys.get shouldBe Set("Main.scala", "build.sbt")
      chosen shouldBe Seq("Main.scala")
      single.get shouldBe None
      m.getByText("Main.scala").closest(".uni-list__row").getAttribute("aria-selected") shouldBe
        "true"

      tree.focus()
      fireEvent.keyDown(tree, "Home")
      fireEvent.keyDown(tree, "Escape")
      keys.get shouldBe Set.empty
      // Shift+Arrow extends over the visible rows; Shift+Right still opens or moves, never extends
      fireEvent.keyDown(tree, "ArrowDown", shiftKey = true)
      keys.get shouldBe Set("src", "Main.scala")
      fireEvent.keyDown(tree, "ArrowLeft", shiftKey = true)
      activeRow(tree).map(_.textContent) shouldBe Some("src")
      keys.get shouldBe Set("src", "Main.scala")
      fireEvent.keyDown(tree, "a", ctrlKey = true)
      keys.get shouldBe Set("src", "Main.scala", "Util.scala", "build.sbt")
    }
  }

  test("closing a row in a multi-select tree deselects the rows it hides") {
    val expanded = Rx.variable(Set("src"))
    val keys     = Rx.variable(Set("Main.scala", "Util.scala", "build.sbt"))
    var veto     = false
    var changes  = Seq.empty[String]
    val m        = mount(
      Tree(
        Rx.const(files),
        children = (f: FileNode) => f.kids,
        key = _.name,
        render = f => span(f.name)
      ).withExpanded(expanded)
        .withMultiSelect(keys)
        .onChange { d =>
          changes :+= d.key
          if veto && d.key == "selected" then
            d.cancel()
        }
    )
    val tree = m.get(".uni-tree").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      // The app may keep hidden keys: veto the deselection, and the row still closes
      veto = true
      fireEvent.click(m.get(".uni-tree__chevron"))
      expanded.get shouldBe Set.empty
      keys.get shouldBe Set("Main.scala", "Util.scala", "build.sbt")
      changes shouldBe Seq("expanded", "selected")
      // Opening never changes the selection
      veto = false
      changes = Seq.empty
      fireEvent.click(m.get(".uni-tree__chevron"))
      changes shouldBe Seq("expanded")
      tree.focus()
      fireEvent.keyDown(tree, "Home")
      fireEvent.keyDown(tree, "ArrowLeft")
      expanded.get shouldBe Set.empty
      keys.get shouldBe Set("build.sbt")
      rowTexts(m) shouldBe Seq("src", "build.sbt")
    }
  }

  private case class Call(id: Int, method: String, millis: Double)

  private val calls = Seq(Call(1, "list", 4.0), Call(2, "send", 12.5), Call(3, "get", 1.5))

  test("a data table sorts by its headers and labels rows and columns") {
    val sort = Rx.variable(Option.empty[SortBy])
    val m    = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f"))
            .sortBy(_.millis)
            .alignEnd,
          Column[Call]("id", "Id", cell = c => span(c.id.toString))
        )
      ).withLabel("Calls").withSort(sort)
    )
    def methods = m.queryAll(".uni-list__row").map(_.querySelector(".uni-table__cell").textContent)
    settle().map { _ =>
      val table = m.get(".uni-table")
      table.getAttribute("role") shouldBe "grid"
      table.getAttribute("aria-rowcount") shouldBe "4"
      table.getAttribute("aria-colcount") shouldBe "3"
      methods shouldBe Seq("list", "send", "get")
      m.get(".uni-list__row").getAttribute("aria-rowindex") shouldBe "2"

      val headers = m.queryAll("[role=columnheader]")
      headers.map(_.getAttribute("aria-sort")) shouldBe Seq("none", "none", null)
      // The unsortable column has no button
      headers(2).querySelector("button") shouldBe null

      fireEvent.click(m.getByText("Time"))
      sort.get shouldBe Some(SortBy("millis", SortDirection.Ascending))
      methods shouldBe Seq("get", "list", "send")
      headers(1).getAttribute("aria-sort") shouldBe "ascending"
      fireEvent.click(m.getByText("Time"))
      methods shouldBe Seq("send", "list", "get")
      headers(1).getAttribute("aria-sort") shouldBe "descending"
      fireEvent.click(m.getByText("Time"))
      sort.get shouldBe None
      methods shouldBe Seq("list", "send", "get")
      m.queryAll(".uni-table__cell--end").size shouldBe 4
    }
  }

  test("a data table selects rows with the keyboard") {
    var chosen = Option.empty[Call]
    val m      = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(Column[Call]("method", "Method", cell = c => span(c.method)))
      ).onSelect(c => chosen = Some(c))
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "Enter")
      chosen.map(_.method) shouldBe Some("send")
    }
  }

  test("a multi-select data table extends with Shift and keeps grid keys") {
    val keys = Rx.variable(Set.empty[Int])
    val m    = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(c.millis.toString))
        )
      ).withMultiSelect(keys)
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.getAttribute("aria-multiselectable") shouldBe "true"
      table.focus()
      fireEvent.keyDown(table, "ArrowDown", shiftKey = true)
      keys.get shouldBe Set(1, 2)
      fireEvent.keyDown(table, "ArrowRight")
      activeRow(table).map(_.textContent) shouldBe Some("12.5")
      fireEvent.keyDown(table, "End", ctrlKey = true, shiftKey = true)
      keys.get shouldBe Set(1, 2, 3)
      // Shift+Home and Shift+End extend over rows and keep the column
      fireEvent.keyDown(table, "Home", shiftKey = true)
      keys.get shouldBe Set(1)
      activeRow(table).map(_.textContent) shouldBe Some("4")
      fireEvent.keyDown(table, "End", shiftKey = true)
      keys.get shouldBe Set(1, 2, 3)
      // Plain Home still moves within the row
      fireEvent.keyDown(table, "Home")
      activeRow(table).map(_.textContent) shouldBe Some("get")
      // Ctrl+Shift+Home also goes to the first cell, as Ctrl+Home does
      fireEvent.keyDown(table, "ArrowRight")
      fireEvent.keyDown(table, "Home", ctrlKey = true, shiftKey = true)
      activeRow(table).map(_.textContent) shouldBe Some("list")
      keys.get shouldBe Set(1)
      fireEvent.keyDown(table, "End", ctrlKey = true, shiftKey = true)
      keys.get shouldBe Set(1, 2, 3)
      fireEvent.click(m.getByText("list"), ctrlKey = true)
      keys.get shouldBe Set(2, 3)
      m.getByText("list").closest(".uni-list__row").getAttribute("aria-selected") shouldBe "false"
      m.getByText("get").closest(".uni-list__row").getAttribute("aria-selected") shouldBe "true"
    }
  }

  test("a data table moves by cell and names the active cell") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f")),
          Column[Call]("id", "Id", cell = c => span(c.id.toString))
        )
      )
    )
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def cell   = activeRow(table).map(_.textContent)
    def marked = m.queryAll(".uni-table__cell[data-active='true']").map(_.textContent)
    settle().map { _ =>
      table.focus()
      cell shouldBe Some("list")
      activeRow(table).map(_.getAttribute("role")) shouldBe Some("gridcell")
      marked shouldBe Seq("list")

      fireEvent.keyDown(table, "ArrowRight")
      cell shouldBe Some("4.0")
      // Up and Down keep the column
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("12.5")
      fireEvent.keyDown(table, "End")
      cell shouldBe Some("2")
      // Right stops at the end of the row
      fireEvent.keyDown(table, "ArrowRight")
      cell shouldBe Some("2")
      fireEvent.keyDown(table, "Home")
      cell shouldBe Some("send")
      fireEvent.keyDown(table, "ArrowLeft")
      cell shouldBe Some("send")
      // Ctrl+End goes to the last cell of the last row, Meta+Home to the header's first cell
      fireEvent.keyDown(table, "End", ctrlKey = true)
      cell shouldBe Some("3")
      fireEvent.keyDown(table, "Home", metaKey = true)
      cell shouldBe Some("Method")
      marked shouldBe Seq("Method")
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("list")

      // A click makes the cell active and selects its row
      fireEvent.click(m.getByText("1.5"))
      cell shouldBe Some("1.5")
      m.queryAll(".uni-list__row[aria-selected='true']").map(_.textContent.take(3)) shouldBe
        Seq("get")
    }
  }

  test("a data table scrolls a wide row to the active cell and leaves modified arrows alone") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns =
          (
            1 to 6
          ).map(n =>
            Column[Call](s"c${n}", s"C${n}", cell = c => span(s"${c.id}-${n}")).withWidth("200px")
          )
      )(styleAttr += "width: 300px; height: 200px")
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def cell  = activeRow(table).map(_.textContent)
    settle().map { _ =>
      table.focus()
      fireEvent.keyDown(table, "End")
      cell shouldBe Some("1-6")
      (
        table.scrollLeft > 0
      ) shouldBe true
      // The row doesn't clip the cell it scrolled to
      val r   = activeRow(table).get.getBoundingClientRect()
      val hit = dom.document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)
      (
        hit != null && hit.closest(".uni-table__cell") == activeRow(table).get
      ) shouldBe true
      fireEvent.keyDown(table, "Home")
      table.scrollLeft shouldBe 0

      // Alt+Arrow and Ctrl or ⌘ with Left or Right belong to the app or the browser
      fireEvent.keyDown(table, "ArrowRight", altKey = true) shouldBe true
      fireEvent.keyDown(table, "ArrowRight", metaKey = true) shouldBe true
      fireEvent.keyDown(table, "ArrowRight", shiftKey = true) shouldBe true
      cell shouldBe Some("1-1")
      // Shift+End still moves along the row, not to the last row
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "End", shiftKey = true)
      cell shouldBe Some("2-6")
    }
  }

  test("a data table moves into its header row and sorts from the keyboard") {
    val sort     = Rx.variable(Option.empty[SortBy])
    val rowSel   = Rx.variable(Option.empty[Int])
    var cancelIt = false
    val m        = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)).sortBy(_.method),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f")).sortBy(_.millis),
          Column[Call]("id", "Id", cell = c => span(c.id.toString))
        )
      ).withSort(sort)
        .withSelected(rowSel)
        .onChange { d =>
          if cancelIt then
            d.cancel()
        }
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def cell  = activeRow(table).map(_.textContent)
    settle().map { _ =>
      // Sort buttons are no tab stops of their own
      m.queryAll(".uni-table__sort").map(_.getAttribute("tabindex")) shouldBe Seq("-1", "-1")
      table.focus()
      fireEvent.keyDown(table, "ArrowRight")
      fireEvent.keyDown(table, "ArrowUp")
      cell shouldBe Some("Time")
      activeRow(table).map(_.getAttribute("role")) shouldBe Some("columnheader")
      m.queryAll("[data-active='true']").map(_.textContent) shouldBe Seq("Time")
      // Up stays on the header; Left, Right, Home, and End move along it
      fireEvent.keyDown(table, "ArrowUp")
      cell shouldBe Some("Time")
      fireEvent.keyDown(table, "End")
      cell shouldBe Some("Id")
      fireEvent.keyDown(table, "Home")
      cell shouldBe Some("Method")

      // Enter and Space sort as a click does, and never select a row
      fireEvent.keyDown(table, "Enter")
      sort.get shouldBe Some(SortBy("method"))
      fireEvent.keyDown(table, " ")
      sort.get shouldBe Some(SortBy("method", SortDirection.Descending))
      rowSel.get shouldBe None
      cancelIt = true
      fireEvent.keyDown(table, "Enter")
      sort.get shouldBe Some(SortBy("method", SortDirection.Descending))
      cancelIt = false
      // An unsortable header does nothing
      fireEvent.keyDown(table, "End")
      fireEvent.keyDown(table, "Enter")
      sort.get shouldBe Some(SortBy("method", SortDirection.Descending))
      // Modified moves stay on the header and never touch the rows behind it
      fireEvent.keyDown(table, "ArrowDown", ctrlKey = true)
      fireEvent.keyDown(table, "End", shiftKey = true)
      cell shouldBe Some("Id")
      rowSel.get shouldBe None

      // Down goes back to the first row (sorted by method, descending) and keeps the column
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("2")
      // Ctrl+End from the header goes to the last cell of the last row
      fireEvent.keyDown(table, "Home", ctrlKey = true)
      cell shouldBe Some("Method")
      fireEvent.keyDown(table, "End", ctrlKey = true)
      cell shouldBe Some("3")

      // A click on a header makes it active and keeps the focus on the grid
      fireEvent.click(m.getByText("Time"))
      cell shouldBe Some("Time")
      active shouldBe table
      sort.get shouldBe Some(SortBy("millis"))
    }
  }

  test("a data table without rows starts on its header") {
    val m = mount(
      DataTable(
        Rx.const(Seq.empty[Call]),
        key = _.id,
        columns = Seq(Column[Call]("method", "Method", cell = c => span(c.method)))
      )
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      activeRow(table).map(_.textContent) shouldBe Some("Method")
      fireEvent.keyDown(table, "ArrowDown")
      activeRow(table).map(_.textContent) shouldBe Some("Method")
    }
  }

  test("Enter and F2 move into a cell widget, Tab cycles in the cell, and Escape returns") {
    var chosen = Option.empty[Int]
    val m      = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call](
            "actions",
            "Actions",
            cell = c => span(htmlButton("Open"), htmlButton("Copy"))
          )
        )
      ).onSelect(c => chosen = Some(c.id))
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      // Widgets in cells leave the tab order
      m.queryAll(".uni-list__row button").map(_.getAttribute("tabindex")).distinct shouldBe
        Seq("-1")
      table.focus()
      // F2 on a cell without a widget does nothing; Enter selects as before
      fireEvent.keyDown(table, "F2")
      active shouldBe table
      fireEvent.keyDown(table, "Enter")
      chosen shouldBe Some(1)
      chosen = None

      fireEvent.keyDown(table, "ArrowRight")
      fireEvent.keyDown(table, "Enter")
      active.textContent shouldBe "Open"
      chosen shouldBe None
      // Tab and Shift+Tab cycle through the cell's widgets
      fireEvent.keyDown(active, "Tab")
      active.textContent shouldBe "Copy"
      fireEvent.keyDown(active, "Tab")
      active.textContent shouldBe "Open"
      fireEvent.keyDown(active, "Tab", shiftKey = true)
      active.textContent shouldBe "Copy"
      // The widget keeps its own keys
      fireEvent.keyDown(active, "ArrowDown")
      active.textContent shouldBe "Copy"
      fireEvent.keyDown(active, "Escape")
      active shouldBe table
      activeRow(table).map(_.textContent) shouldBe Some("OpenCopy")

      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "F2")
      active.textContent shouldBe "Open"
      fireEvent.keyDown(active, "F2")
      active shouldBe table
      // A widget that handles Escape itself keeps the focus
      fireEvent.keyDown(table, "Enter")
      val open = active
      open.addEventListener("keydown", (e: dom.KeyboardEvent) => e.preventDefault())
      fireEvent.keyDown(open, "Escape")
      active shouldBe open
    }
  }

  test("a data table brings the focus back when a focused cell widget's row goes away") {
    val rows = Rx.variable(calls)
    val m    = mount(
      DataTable(
        rows,
        key = _.id,
        columns = Seq(Column[Call]("open", "Open", cell = c => htmlButton(s"Open ${c.id}")))
      )
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle()
      .flatMap { _ =>
        table.focus()
        fireEvent.keyDown(table, "ArrowDown")
        fireEvent.keyDown(table, "Enter")
        active.textContent shouldBe "Open 2"
        rows := calls.filterNot(_.id == 2)
        settle()
      }
      .map { _ =>
        active shouldBe table
      }
  }

  test("a data table selects one cell with withSelectedCell") {
    val cellVar = Rx.variable(Option.empty[CellKey[Int]])
    val rowSel  = Rx.variable(Option.empty[Int])
    val keys    = scala.collection.mutable.ArrayBuffer.empty[String]
    var chosen  = Option.empty[Int]
    val m       = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f"))
        )
      ).withSelected(rowSel)
        .withMultiSelect(Rx.variable(Set.empty[Int]))
        .withSelectedCell(cellVar)
        .onSelect(c => chosen = Some(c.id))
        .onChange(d => keys += d.key)
    )
    val table         = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def selectedCells = m.queryAll(".uni-table__cell[aria-selected='true']").map(_.textContent)
    settle().map { _ =>
      // Rows carry no selection, and the multiple-selection keys are off
      table.getAttribute("aria-multiselectable") shouldBe null
      m.queryAll(".uni-list__row[aria-selected]").size shouldBe 0
      m.queryAll(".uni-list__row .uni-table__cell[aria-selected='false']").size shouldBe 6
      table.focus()
      fireEvent.keyDown(table, "ArrowRight")
      fireEvent.keyDown(table, "Enter")
      cellVar.get shouldBe Some(CellKey(1, "millis"))
      chosen shouldBe Some(1)
      selectedCells shouldBe Seq("4.0")
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, " ")
      cellVar.get shouldBe Some(CellKey(2, "millis"))
      fireEvent.keyDown(table, "a", ctrlKey = true)
      fireEvent.click(m.getByText("get"))
      cellVar.get shouldBe Some(CellKey(3, "method"))
      chosen shouldBe Some(3)
      selectedCells shouldBe Seq("get")
      rowSel.get shouldBe None
      keys.distinct shouldBe Seq("selectedCell")
    }
  }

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
      selectedCells(m) shouldBe
        Seq("1b", "1c", "2b", "2c", "3b", "3c", "4b", "4c")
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

  test("a data table header shows a subtitle under its label") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "method", cell = c => span(c.method))
            .withSubtitle("varchar")
            .sortBy(_.method),
          Column[Call]("millis", "millis", cell = c => span(f"${c.millis}%.1f"))
            .withSubtitle("double")
            .alignEnd,
          Column[Call]("id", "id", cell = c => span(c.id.toString))
        )
      ).withLabel("Results")
    )
    settle().map { _ =>
      val headers = m.queryAll("[role=columnheader]")
      m.queryAll(".uni-table__subtitle").map(_.textContent) shouldBe Seq("varchar", "double")
      // A sortable header: the sort button holds both lines, named by the label alone
      val sortButton = headers(0).querySelector("button")
      sortButton.querySelector(".uni-table__subtitle") shouldNotBe null
      sortButton.getAttribute("aria-label") shouldBe "method"
      val sub = headers(0).querySelector(".uni-table__subtitle")
      sub.getAttribute("aria-hidden") shouldBe "true"
      sortButton.getAttribute("aria-describedby") shouldBe sub.id
      // An unsortable header is named and described itself
      headers(1).getAttribute("aria-label") shouldBe "millis"
      headers(1).getAttribute("aria-describedby") shouldBe
        headers(1).querySelector(".uni-table__subtitle").id
      // An end-aligned header puts both lines at the end
      val heading = headers(1).querySelector(".uni-table__heading")
      dom.window.getComputedStyle(heading).getPropertyValue("align-items") shouldBe "flex-end"
      // A header without a subtitle stays as before, and the header row grows to fit two lines
      headers(2).getAttribute("aria-label") shouldBe null
      headers(2).querySelector(".uni-table__heading") shouldBe null
      val row = m.get(".uni-table__header-row").asInstanceOf[dom.HTMLElement]
      (
        row.offsetHeight > 32
      ) shouldBe true
      // A click on the subtitle sorts, as on the label
      fireEvent.click(sub)
      headers(0).getAttribute("aria-sort") shouldBe "ascending"
    }
  }

  test("a data table with noSelection selects nothing and still runs onSelect") {
    val rowSel  = Rx.variable(Option.empty[Int])
    val keys    = Rx.variable(Set.empty[Int])
    val cellVar = Rx.variable(Option.empty[CellKey[Int]])
    val changes = scala.collection.mutable.ArrayBuffer.empty[String]
    var chosen  = Seq.empty[Int]
    val m       = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f"))
        )
      ).withSelected(rowSel)
        .withMultiSelect(keys)
        .withSelectedCell(cellVar)
        .noSelection()
        .onSelect(c => chosen :+= c.id)
        .onChange(d => changes += d.key)
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.getAttribute("aria-multiselectable") shouldBe null
      fireEvent.click(m.getByText("send"))
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "ArrowRight")
      fireEvent.keyDown(table, "Enter")
      fireEvent.keyDown(table, " ")
      fireEvent.keyDown(table, "a", ctrlKey = true)
      fireEvent.click(m.getByText("list"), shiftKey = true)
      // Clicks and Enter activate rows, but nothing is selected or written
      chosen shouldBe Seq(2, 3, 3, 1)
      m.queryAll("[aria-selected]").size shouldBe 0
      rowSel.get shouldBe None
      keys.get shouldBe Set.empty
      cellVar.get shouldBe None
      changes shouldBe Seq.empty
      // The keys still move the active cell
      table.getAttribute("aria-activedescendant") shouldBe
        m.getByText("list").closest("[role=gridcell]").id
    }
  }

  test("a data table with noSelection starts focus at the first row, not a cell variable") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f"))
        )
      ).withSelectedCell(Rx.variable(Some(CellKey(2, "millis")))).noSelection()
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      table.getAttribute("aria-activedescendant") shouldBe
        m.getByText("list").closest("[role=gridcell]").id
    }
  }

  test("a data table centers its headers with withCenteredHeaders") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "method", cell = c => span(c.method))
            .withSubtitle("varchar")
            .sortBy(_.method),
          Column[Call]("millis", "millis", cell = c => span(f"${c.millis}%.1f")).alignEnd
        )
      ).withCenteredHeaders()
    )
    settle().map { _ =>
      val headers = m.queryAll("[role=columnheader]")
      headers.map(h => dom.window.getComputedStyle(h).getPropertyValue("justify-content")) shouldBe
        Seq("center", "center")
      val heading = headers(0).querySelector(".uni-table__heading")
      dom.window.getComputedStyle(heading).getPropertyValue("align-items") shouldBe "center"
      // Cells keep their own alignment
      val cell = m.getByText("4.0").closest("[role=gridcell]")
      dom.window.getComputedStyle(cell).getPropertyValue("justify-content") shouldBe "flex-end"
    }
  }

  private case class Num(id: Int)
  private def nums(n: Int): Seq[Num] =
    (
      1 to n
    ).map(Num(_))

  private val numColumns = Seq(
    Column[Num]("id", "Id", cell = r => span(r.id.toString)).sortBy(_.id)
  )

  // Two animation frames, after which resize observers have run
  private def frames(): Rx[Unit] =
    val p = scala.concurrent.Promise[Unit]()
    dom.window.requestAnimationFrame(_ => dom.window.requestAnimationFrame(_ => p.success(())))
    Rx.future(p.future)(using scala.concurrent.ExecutionContext.parasitic)

  private def heightOf(e: dom.Element): Double = e.getBoundingClientRect().height

  test("a data table with withPreviewRows shows the first rows of the sorted rows and a footer") {
    val sort = Rx.variable(Option.empty[SortBy])
    val m    = mount(
      DataTable(Rx.const(nums(1234 + 3)), key = _.id, columns = numColumns)
        .withSort(sort)
        .withPreviewRows(3)
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      rowTexts(m) shouldBe Seq("1", "2", "3")
      val footer = m.get(".uni-table__footer")
      footer.hasAttribute("hidden") shouldBe false
      m.get(".uni-table__more").textContent shouldBe "+1,234 more rows"
      m.get(".uni-table__more").getAttribute("tabindex") shouldBe "-1"
      // Header, three rows, and the footer
      table.getAttribute("aria-rowcount") shouldBe "5"
      m.get(".uni-table__footer-row").getAttribute("aria-rowindex") shouldBe "5"
      m.get(".uni-table__footer-cell").getAttribute("aria-colspan") shouldBe "1"
      // Sorting orders every row, then the preview shows the first ones
      sort := Some(SortBy("id", SortDirection.Descending))
      rowTexts(m) shouldBe Seq("1237", "1236", "1235")
      // A click shows every row, and another folds them back
      fireEvent.click(m.get(".uni-table__more"))
      m.get(".uni-table__more").textContent shouldBe "Show fewer rows"
      table.getAttribute("aria-rowcount") shouldBe "1239"
      fireEvent.click(m.get(".uni-table__more"))
      rowTexts(m) shouldBe Seq("1237", "1236", "1235")
      m.get(".uni-table__more").textContent shouldBe "+1,234 more rows"
    }
  }

  test("the preview footer is the grid's last row for the keys") {
    val m = mount(
      DataTable(Rx.const(nums(4)), key = _.id, columns = numColumns)
        .noSelection()
        .withPreviewRows(2)
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def cell  = activeRow(table).map(_.textContent)
    settle().map { _ =>
      m.get(".uni-table__more").textContent shouldBe "+2 more rows"
      table.focus()
      cell shouldBe Some("1")
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("+2 more rows")
      activeRow(table).map(_.getAttribute("role")) shouldBe Some("gridcell")
      // Down stays on the footer; Enter shows every row and moves on to the first new one
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "Enter")
      rowTexts(m) shouldBe Seq("1", "2", "3", "4")
      cell shouldBe Some("3")
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("Show fewer rows")
      // Folding back keeps the footer active
      fireEvent.keyDown(table, " ")
      rowTexts(m) shouldBe Seq("1", "2")
      fireEvent.keyDown(table, "ArrowUp")
      cell shouldBe Some("2")
      // Ctrl+Home goes to the header from the footer too
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "Home", ctrlKey = true)
      activeRow(table).map(_.getAttribute("role")) shouldBe Some("columnheader")
      // A header click from the footer takes the keys to the header: Enter sorts
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "ArrowDown")
      fireEvent.keyDown(table, "ArrowDown")
      cell shouldBe Some("+2 more rows")
      fireEvent.click(m.get("[role=columnheader]"))
      activeRow(table).map(_.getAttribute("role")) shouldBe Some("columnheader")
      m.queryAll("[data-active='true']").size shouldBe 1
      fireEvent.keyDown(table, "Enter")
      rowTexts(m) shouldBe Seq("1", "2")
      m.get("[role=columnheader]").getAttribute("aria-sort") shouldBe "ascending"
    }
  }

  test("new rows fold a preview again, and a short result has no footer") {
    val rows  = Rx.variable(nums(5))
    val m     = mount(DataTable(rows, key = _.id, columns = numColumns).withPreviewRows(3))
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      fireEvent.click(m.get(".uni-table__more"))
      rowTexts(m).size shouldBe 5
      rows := nums(6)
      rowTexts(m) shouldBe Seq("1", "2", "3")
      m.get(".uni-table__more").textContent shouldBe "+3 more rows"
      rows := nums(3)
      rowTexts(m) shouldBe Seq("1", "2", "3")
      m.get(".uni-table__footer").hasAttribute("hidden") shouldBe true
      table.getAttribute("aria-rowcount") shouldBe "4"
      rows := nums(4)
      m.get(".uni-table__more").textContent shouldBe "+1 more row"
    }
  }

  test("a preview of mapped rows expands, and folds for a different result") {
    // Each subscriber of a mapped Rx gets its own copy of the rows
    val run = Rx.variable(5)
    val m   = mount(DataTable(run.map(nums), key = _.id, columns = numColumns).withPreviewRows(2))
    settle().map { _ =>
      fireEvent.click(m.get(".uni-table__more"))
      rowTexts(m) shouldBe Seq("1", "2", "3", "4", "5")
      m.get(".uni-table__more").textContent shouldBe "Show fewer rows"
      run := 6
      rowTexts(m) shouldBe Seq("1", "2")
      m.get(".uni-table__more").textContent shouldBe "+4 more rows"
    }
  }

  // A table whose rows follow its sort, as a top-rows query does. Row "b" is second by name and
  // first by value, but the rows by value put it third by name.
  private case class Score(name: String, value: Int)

  private def topScores(s: Option[SortBy]): Seq[Score] =
    s.map(_.column) match
      case Some("value") =>
        Seq(Score("b", 9), Score("a2", 8), Score("a1", 7))
      case _ =>
        Seq(Score("a", 1), Score("b", 9), Score("c", 0))

  private val scoreColumns = Seq(
    Column[Score]("name", "Name", cell = r => span(input(), r.name)).sortBy(_.name),
    Column[Score]("value", "Value", cell = r => span(r.value.toString)).sortBy(_.value)
  )

  for
    (kind, scores) <- Seq[(String, RxVar[Option[SortBy]] => Rx[Seq[Score]])](
      "mapped"   -> (_.map(topScores)),
      "computed" -> (Rx.computed(_)(topScores))
    )
    preview <- Seq(true, false)
  do
    test(
      s"a data table keeps the active cell and the focus when ${kind} rows follow its sort (preview: ${preview})"
    ) {
      val sort = Rx.variable(Option(SortBy("name", SortDirection.Ascending)))
      val base = DataTable(scores(sort), key = (r: Score) => r.name, columns = scoreColumns)
        .withSort(sort)
      val m = mount(
        if preview then
          base.withPreviewRows(2)
        else
          base
      )
      val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
      settle().map { _ =>
        table.focus()
        fireEvent.keyDown(table, "ArrowDown")
        val cell = activeRow(table)
        cell.map(_.textContent) shouldBe Some("b")
        val field = m.queryAll(".uni-list__row input").apply(1).asInstanceOf[dom.HTMLElement]
        field.focus()
        sort := Some(SortBy("value", SortDirection.Descending))
        rowTexts(m).map(_.takeWhile(!_.isDigit)).head shouldBe "b"
        (
          activeRow(table) == cell
        ) shouldBe true
        (
          active eq field
        ) shouldBe true
      }
    }

  end for

  for preview <- Seq(true, false) do
    test(
      s"a data table keeps the active cell and the focus when its rows subscribe to the sort last (preview: ${preview})"
    ) {
      val sort   = Rx.variable(Option(SortBy("name", SortDirection.Ascending)))
      val source = Rx.variable(0)
      // Each new source subscribes to the sort again, after the table has
      val scores = source.flatMap(_ => sort.map(topScores))
      val base   = DataTable(scores, key = (r: Score) => r.name, columns = scoreColumns).withSort(
        sort
      )
      val m = mount(
        if preview then
          base.withPreviewRows(2)
        else
          base
      )
      val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
      settle().map { _ =>
        source := 1
        table.focus()
        fireEvent.keyDown(table, "ArrowDown")
        val cell = activeRow(table)
        cell.map(_.textContent) shouldBe Some("b")
        val field = m.queryAll(".uni-list__row input").apply(1).asInstanceOf[dom.HTMLElement]
        field.focus()
        sort := Some(SortBy("value", SortDirection.Descending))
        rowTexts(m).map(_.takeWhile(!_.isDigit)).head shouldBe "b"
        (
          activeRow(table) == cell
        ) shouldBe true
        (
          active eq field
        ) shouldBe true
      }
    }

  end for

  test("a tree keeps the active row when its roots follow the open rows") {
    case class Node(id: String, kids: Seq[Node])
    val open = Rx.variable(Set("a"))
    // "x" is under whichever root is open
    val roots = open.map { e =>
      Seq("a", "b").map(id => Node(id, Seq("x").filter(_ => e.contains(id)).map(Node(_, Nil))))
    }
    val m = mount(
      Tree(roots, children = (_: Node).kids, key = (_: Node).id, render = (n: Node) => span(n.id))
        .withExpanded(open)
    )
    val tree = m.get(".uni-tree")
    settle().map { _ =>
      tree.asInstanceOf[dom.HTMLElement].focus()
      fireEvent.keyDown(tree, "ArrowDown")
      activeRow(tree).map(_.textContent) shouldBe Some("x")
      open := Set("b")
      rowTexts(m) shouldBe Seq("a", "b", "x")
      activeRow(tree).map(_.textContent) shouldBe Some("x")
    }
  }

  test("a data table with withAutoHeight is as tall as its rows, up to a count") {
    val rows = Rx.variable(nums(3))
    val m    = mount(
      DataTable(rows, key = _.id, columns = numColumns.map(_.withSubtitle("integer")))
        .withAutoHeight(maxRows = 5)
    )
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def header = heightOf(m.get(".uni-table__header"))
    settle()
      .flatMap(_ => frames())
      .flatMap { _ =>
        // The subtitle makes the header taller than a row
        (
          header > 32
        ) shouldBe true
        (
          math.abs(table.clientHeight - (header + 3 * 32)) <= 1
        ) shouldBe true
        table.scrollHeight shouldBe table.clientHeight
        rows := nums(50)
        frames().map { _ =>
          (
            math.abs(table.clientHeight - (header + 5 * 32)) <= 1
          ) shouldBe true
          (
            table.scrollHeight > table.clientHeight
          ) shouldBe true
        }
      }
  }

  test("an auto height follows a header whose height changes alone") {
    val m = mount(
      DataTable(Rx.const(nums(3)), key = _.id, columns = numColumns).withAutoHeight(maxRows = 5)
    )
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    val header = m.get(".uni-table__header-row").asInstanceOf[dom.HTMLElement]
    // Long enough for the first layout's own passes to end
    settle()
      .flatMap(_ => frames())
      .flatMap(_ => frames())
      .flatMap(_ => frames())
      .flatMap { _ =>
        val before = table.clientHeight
        // As a web font that loads late makes the header taller
        header.style.minHeight = "60px"
        frames()
          .flatMap(_ => frames())
          .map { _ =>
            table.clientHeight shouldBe before + 28
            table.scrollHeight shouldBe table.clientHeight
          }
      }
  }

  test("the header text of an end-aligned sortable column lines up with its cells") {
    val m = mount(
      DataTable(
        Rx.const(nums(3)),
        key = _.id,
        columns = Seq(
          Column[Num]("a", "A", cell = r => span(r.id.toString)).sortBy(_.id).alignEnd,
          Column[Num]("b", "B", cell = r => span(r.id.toString))
            .withSubtitle("integer")
            .sortBy(_.id)
            .alignEnd
        )
      )
    )
    def right(e: dom.Element): Double = e.getBoundingClientRect().right
    def gaps: Seq[Double]             =
      val row   = m.queryAll(".uni-list__row").head
      val cells = row.querySelectorAll(".uni-table__cell > span").toSeq
      val texts = m.queryAll(".uni-table__sort > span:not(.uni-table__sort-icon)")
      texts.zip(cells).map((t, c) => math.abs(right(t) - right(c)))
    settle().map { _ =>
      gaps.size shouldBe 2
      gaps.forall(_ < 0.6) shouldBe true
      // Sorting shows the arrow without moving the text
      fireEvent.click(m.queryAll(".uni-table__sort").head)
      gaps.forall(_ < 0.6) shouldBe true
    }
  }

  test("an auto height takes in the preview footer, and the footer hides no row") {
    val m = mount(
      DataTable(Rx.const(nums(40)), key = _.id, columns = numColumns)
        .withPreviewRows(4)
        .withAutoHeight(maxRows = 10)
    )
    val table  = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    def header = heightOf(m.get(".uni-table__header"))
    def footer = heightOf(m.get(".uni-table__footer"))
    settle()
      .flatMap(_ => frames())
      .flatMap { _ =>
        (
          math.abs(table.clientHeight - (header + 4 * 32 + footer)) <= 1
        ) shouldBe true
        table.scrollHeight shouldBe table.clientHeight
        fireEvent.click(m.get(".uni-table__more"))
        frames().map { _ =>
          (
            math.abs(table.clientHeight - (header + 10 * 32 + footer)) <= 1
          ) shouldBe true
          // The click left the footer active; Up scrolls the last row into view above it
          activeRow(table).map(_.textContent) shouldBe Some("Show fewer rows")
          fireEvent.keyDown(table, "ArrowUp")
          val last = activeRow(table).get.closest(".uni-list__row").getBoundingClientRect()
          val foot = m.get(".uni-table__footer").getBoundingClientRect()
          activeRow(table).map(_.textContent) shouldBe Some("40")
          (
            last.bottom <= foot.top + 1
          ) shouldBe true
        }
      }
  }

  test("an app height wins over withAutoHeight") {
    val m = mount(
      DataTable(Rx.const(nums(2)), key = _.id, columns = numColumns).withAutoHeight(maxRows = 5)(
        styleAttr += "height: 300px"
      )
    )
    settle()
      .flatMap(_ => frames())
      .map { _ =>
        heightOf(m.get(".uni-table")) shouldBe 300
      }
  }

  test("a list keeps vertical scrolls but lets sideways scrolls reach an outer scroller") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(Column[Call]("method", "Method", cell = c => span(c.method)))
      )
    )
    settle().map { _ =>
      val style = dom.window.getComputedStyle(m.get(".uni-list"))
      style.getPropertyValue("overscroll-behavior-y") shouldBe "contain"
      style.getPropertyValue("overscroll-behavior-x") shouldBe "auto"
    }
  }

  test("focus starts at the selected cell") {
    val m = mount(
      DataTable(
        Rx.const(calls),
        key = _.id,
        columns = Seq(
          Column[Call]("method", "Method", cell = c => span(c.method)),
          Column[Call]("millis", "Time", cell = c => span(f"${c.millis}%.1f"))
        )
      ).withSelectedCell(Rx.variable(Some(CellKey(2, "millis"))))
    )
    val table = m.get(".uni-table").asInstanceOf[dom.HTMLElement]
    settle().map { _ =>
      table.focus()
      activeRow(table).map(_.textContent) shouldBe Some("12.5")
    }
  }

  test("nextColumn moves along a row and stops at its ends") {
    DataTable.nextColumn("ArrowRight", 0, 3) shouldBe Some(1)
    DataTable.nextColumn("ArrowRight", 2, 3) shouldBe Some(2)
    DataTable.nextColumn("ArrowLeft", 0, 3) shouldBe Some(0)
    DataTable.nextColumn("End", 0, 3) shouldBe Some(2)
    DataTable.nextColumn("Home", 2, 3) shouldBe Some(0)
    DataTable.nextColumn("ArrowDown", 1, 3) shouldBe None
    DataTable.nextColumn("ArrowRight", 0, 0) shouldBe None
    // Right to left, Left moves toward the last cell
    DataTable.nextColumn("ArrowLeft", 0, 3, rtl = true) shouldBe Some(1)
    DataTable.nextColumn("ArrowRight", 1, 3, rtl = true) shouldBe Some(0)
  }

  test("sort helpers cycle the direction and leave unknown columns unsorted") {
    DataTable.nextSort(None, "a") shouldBe Some(SortBy("a"))
    DataTable.nextSort(Some(SortBy("a")), "a") shouldBe Some(SortBy("a", SortDirection.Descending))
    DataTable.nextSort(Some(SortBy("a", SortDirection.Descending)), "a") shouldBe None
    DataTable.nextSort(Some(SortBy("a", SortDirection.Descending)), "b") shouldBe Some(SortBy("b"))
    val cols = Seq(Column[Call]("millis", "Time", cell = c => span("")).sortBy(_.millis))
    DataTable.sortRows(calls, cols, Some(SortBy("nope"))) shouldBe calls
  }

  private def commands(log: RxVar[Seq[String]]): Seq[Command] = Seq(
    Command("new", "New chat").withGroup("Chat").onRun(() => log.update(_ :+ "new")),
    Command("dock", "Toggle dock")
      .withGroup("View")
      .withShortcut("⌘⇧B")
      .onRun(() => log.update(_ :+ "dock")),
    Command("theme", "Theme: Night")
      .withGroup("View")
      .withKeywords("dark")
      .onRun(() => log.update(_ :+ "theme"))
  )

  private def paletteInput: dom.HTMLInputElement = find(".uni-palette__input")
    .get
    .asInstanceOf[dom.HTMLInputElement]

  private def paletteItems: Seq[String] =
    dom.document.querySelectorAll(".uni-palette__item .uni-palette__label").map(_.textContent).toSeq

  test("a command palette lists commands by group, filters as you type, and runs one") {
    val open   = Rx.variable(false)
    val log    = Rx.variable(Seq.empty[String])
    val m      = mount(div(htmlButton("Opener"), CommandPalette(open, Rx.const(commands(log)))))
    val opener = m.getByText("Opener").asInstanceOf[dom.HTMLElement]
    opener.focus()
    open := true
    settle().map { _ =>
      (
        active eq paletteInput
      ) shouldBe true
      find(".uni-dialog--palette").map(_.getAttribute("aria-label")) shouldBe
        Some("Command palette")
      paletteInput.getAttribute("role") shouldBe "combobox"
      paletteItems shouldBe Seq("New chat", "Toggle dock", "Theme: Night")
      dom.document.querySelectorAll(".uni-palette__group").map(_.textContent).toSeq shouldBe
        Seq("Chat", "View")
      // The first result is highlighted
      Option(paletteInput.getAttribute("aria-activedescendant"))
        .flatMap(id => Option(dom.document.getElementById(id)))
        .map(_.textContent) shouldBe Some("New chat")

      fireEvent.input(paletteInput, "tgd")
      paletteItems shouldBe Seq("Toggle dock")
      find(".uni-palette__group") shouldBe None
      dom.document.querySelectorAll(".uni-palette__match").map(_.textContent).toSeq shouldBe
        Seq("T", "g", "d")

      fireEvent.keyDown(paletteInput, "Enter")
      log.get shouldBe Seq("dock")
      open.get shouldBe false
      // uni-ui.css is loaded here, so the palette is still fading out
      find(".uni-dialog--palette").map(_.getAttribute("data-state")) shouldBe Some("closed")
      (
        active eq opener
      ) shouldBe true
    }
  }

  test("a command palette matches keywords, shows an empty state, and starts empty again") {
    val open = Rx.variable(true)
    val log  = Rx.variable(Seq.empty[String])
    mount(CommandPalette(open, Rx.const(commands(log))).withEmptyText("Nothing here"))
    settle().flatMap { _ =>
      fireEvent.input(paletteInput, "dark")
      paletteItems shouldBe Seq("Theme: Night")
      fireEvent.input(paletteInput, "zzz")
      paletteItems shouldBe Seq.empty
      find(".uni-palette__empty").map(_.textContent) shouldBe Some("Nothing here")
      fireEvent.keyDown(paletteInput, "Enter")
      log.get shouldBe Seq.empty
      fireEvent.keyDown(paletteInput, "Escape")
      open.get shouldBe false
      open := true
      settle().map { _ =>
        paletteInput.value shouldBe ""
        paletteItems.size shouldBe 3
      }
    }
  }

  test("arrow keys in a command palette wrap, and a click runs a command") {
    val open = Rx.variable(true)
    val log  = Rx.variable(Seq.empty[String])
    mount(CommandPalette(open, Rx.const(commands(log))))
    def highlighted = Option(paletteInput.getAttribute("aria-activedescendant"))
      .flatMap(id => Option(dom.document.getElementById(id)))
      .map(_.querySelector(".uni-palette__label").textContent)
    settle().map { _ =>
      fireEvent.keyDown(paletteInput, "ArrowUp")
      highlighted shouldBe Some("Theme: Night")
      fireEvent.keyDown(paletteInput, "ArrowDown")
      highlighted shouldBe Some("New chat")
      fireEvent.click(dom.document.querySelectorAll(".uni-palette__item")(2))
      log.get shouldBe Seq("theme")
      open.get shouldBe false
      // Reopened, the palette highlights the first command, not the one run last
      open := true
      highlighted shouldBe Some("New chat")
    }
  }

end CollectionTest
