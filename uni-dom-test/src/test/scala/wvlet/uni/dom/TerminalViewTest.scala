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
import wvlet.uni.cli.term.{TerminalConfig, TerminalEmulator}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Promise}
import scala.scalajs.js
import scala.language.implicitConversions

class TerminalViewTest extends DomTestSupport:

  private def setup(): (TerminalEmulator, TerminalView, Mounted, mutable.ArrayBuffer[String]) =
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val sent = mutable.ArrayBuffer.empty[String]
    term.onData(sent += _)
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 200px;", view))
    (term, view, m, sent)

  /** Two animation frames of `w`, after which its resize observers have run */
  private def frames(w: dom.Window): Rx[Unit] =
    val p = Promise[Unit]()
    w.requestAnimationFrame(_ => w.requestAnimationFrame(_ => p.success(())))
    Rx.future(p.future)(using ExecutionContext.parasitic)

  private def rowTexts(m: Mounted): Seq[String] =
    val rows = m.container.querySelectorAll(".uni-term-row")
    (0 until rows.length).map(i => rows(i).textContent.replaceAll("\\s+$", ""))

  test("draw rows and styled runs") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("plain \u001b[31mred\u001b[0m\r\nnext")
      view.renderNow()
      val texts = rowTexts(m)
      texts.take(2) shouldBe Seq("plain red", "next")
      val red = m.container.querySelectorAll(".uni-term-row span")
      (0 until red.length).exists(i => red(i).textContent == "red") shouldBe true
    }
  }

  test("fit the terminal to the pane and report the size") {
    val term  = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val view  = TerminalView(term)
    var sizes = Seq.empty[(Int, Int)]
    view.onResize((c, r) => sizes :+= (c, r))
    mount(div(styleAttr -> "width: 400px; height: 200px;", view))
    settle().map { _ =>
      (term.cols > 20) shouldBe true
      (term.rows > 3) shouldBe true
      sizes.lastOption shouldBe Some((term.cols, term.rows))
    }
  }

  test("keep the scrollback while the alternate screen shows") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      term.write("a\r\nb\r\nc")
      view.renderNow()
      term.write("\u001b[?1049hvim")
      view.renderNow()
      val scrollback = m
        .container
        .querySelector(".uni-term-scrollback")
        .asInstanceOf[dom.HTMLElement]
      scrollback.style.display shouldBe "none"
      term.write("\u001b[?1049l")
      view.renderNow()
      scrollback.style.display shouldBe ""
      rowTexts(m) shouldBe Seq("a", "b", "c")
    }
  }

  test("keep scrolled-off lines above the screen") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2))
    val view = TerminalView(term)
    // A pane two rows tall
    val m = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      term.write("a\r\nb\r\nc\r\nd")
      view.renderNow()
      term.rows shouldBe 2
      rowTexts(m) shouldBe Seq("a", "b", "c", "d")
    }
  }

  test("send keys and typed text to the program") {
    val (_, _, m, sent) = setup()
    settle().map { _ =>
      val textarea = m.get("textarea")
      fireEvent.keyDown(textarea, "ArrowUp") shouldBe false
      fireEvent.keyDown(textarea, "c", ctrlKey = true) shouldBe false
      // Plain characters arrive through the input event, so IME and dead keys work
      fireEvent.keyDown(textarea, "x") shouldBe true
      fireEvent.input(textarea, "x")
      fireEvent.keyDown(textarea, "Enter", isComposing = true)
      sent.toSeq shouldBe Seq("\u001b[A", "\u0003", "x")
    }
  }

  test("treat Alt+letter as Meta using the physical key") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val sent = mutable.ArrayBuffer.empty[String]
    term.onData(sent += _)
    val m = mount(TerminalView(term, TerminalViewConfig().withMacOptionIsMeta(true)))
    settle().map { _ =>
      fireEvent.keyDown(m.get("textarea"), "∫", code = "KeyB", altKey = true)
      sent.toSeq shouldBe Seq("\u001bb")
    }
  }

  test("leave AltGr characters to the input event") {
    val (_, _, m, sent) = setup()
    settle().map { _ =>
      val textarea = m.get("textarea")
      // AltGr+Q types `@` on a German layout; browsers report it as Ctrl+Alt
      val e = dom.KeyboardEvent(
        "keydown",
        js.Dynamic
          .literal(
            key = "@",
            code = "KeyQ",
            ctrlKey = true,
            altKey = true,
            modifierAltGraph = true,
            bubbles = true,
            cancelable = true
          )
          .asInstanceOf[dom.KeyboardEventInit]
      )
      textarea.dispatchEvent(e) shouldBe true
      fireEvent.input(textarea, "@")
      sent.toSeq shouldBe Seq("@")
    }
  }

  test("show the cursor on the cursor cell") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("ab\u001b[1;2H")
      view.renderNow()
      val cursor = m.container.querySelector(".uni-term-cursor")
      cursor.textContent shouldBe "b"
      term.write("\u001b[?25l")
      view.renderNow()
      m.container.querySelector(".uni-term-cursor") shouldBe null
    }
  }

  private def links(m: Mounted): Seq[dom.Element] =
    val nodes = m.container.querySelectorAll(".uni-term-link")
    (0 until nodes.length).map(nodes(_))

  private def osc8(uri: String, text: String): String =
    s"\u001b]8;;${uri}\u0007${text}\u001b]8;;\u0007"

  test("use Uni's dark theme by default") {
    TerminalViewConfig().theme shouldBe TerminalTheme.uniDark
    TerminalTheme.presets.head shouldBe ("uniDark" -> TerminalTheme.uniDark)
    TerminalTheme.presets.values.forall(_.ansi.size == 16) shouldBe true
  }

  test("switch themes without redrawing rows") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("\u001b[31mred\u001b[0m")
      view.renderNow()
      val pane = m.container.querySelector(".uni-terminal").asInstanceOf[dom.HTMLElement]
      val row  = m.container.querySelector(".uni-term-row")
      pane.style.getPropertyValue("--uni-term-bg") shouldBe TerminalTheme.uniDark.background
      row.innerHTML shouldContain "var(--uni-term-1)"
      view.setTheme(TerminalTheme.solarizedLight)
      pane.style.getPropertyValue("--uni-term-bg") shouldBe TerminalTheme.solarizedLight.background
      pane.style.getPropertyValue("--uni-term-1") shouldBe TerminalTheme.solarizedLight.ansi(1)
      view.currentTheme shouldBe TerminalTheme.solarizedLight
      // The same row element, not a redrawn one
      (m.container.querySelector(".uni-term-row") eq row) shouldBe true
    }
  }

  test("mark only links with an allowed scheme") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write(osc8("https://wvlet.org", "web") + " " + osc8("javascript:alert(1)", "js"))
      view.renderNow()
      val ls = links(m)
      ls.map(_.textContent) shouldBe Seq("web")
      ls.head.getAttribute("title") shouldContain "+click to open https://wvlet.org"
    }
  }

  test("open links with a modifier click through the handler") {
    val (term, view, m, _) = setup()
    val opened             = mutable.ArrayBuffer.empty[String]
    view.onLinkClick(opened += _)
    settle().map { _ =>
      term.write(osc8("https://wvlet.org/uni", "uni"))
      view.renderNow()
      val link = links(m).head
      fireEvent.click(link)
      opened.toSeq shouldBe Seq.empty
      fireEvent.click(link, ctrlKey = true, metaKey = true) shouldBe false
      opened.toSeq shouldBe Seq("https://wvlet.org/uni")
    }
  }

  test("open links with window.open when no handler is set") {
    val (term, view, m, _) = setup()
    val opened             = mutable.ArrayBuffer.empty[(String, String)]
    val win                = dom.window.asInstanceOf[js.Dynamic]
    val original           = win.open
    win.open =
      (
          (uri: String, target: String, features: String) =>
            opened += (uri -> features)
            null
      ): js.Function3[String, String, String, Any]
    settle().map { _ =>
      try
        term.write(osc8("mailto:dev@example.com", "mail"))
        view.renderNow()
        fireEvent.click(links(m).head, ctrlKey = true, metaKey = true)
        opened.toSeq shouldBe Seq("mailto:dev@example.com" -> "noopener,noreferrer")
      finally
        win.open = original
    }
  }

  test("show links as plain text with noLinks") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val view = TerminalView(term, TerminalViewConfig().noLinks())
    val m    = mount(div(styleAttr -> "width: 400px; height: 200px;", view))
    settle().map { _ =>
      term.write(osc8("https://wvlet.org", "web"))
      view.renderNow()
      links(m) shouldBe Seq.empty
      rowTexts(m).head shouldBe "web"
    }
  }

  test("open plain URLs in the output like OSC 8 links") {
    val (term, view, m, _) = setup()
    val opened             = mutable.ArrayBuffer.empty[String]
    view.onLinkClick(opened += _)
    settle().map { _ =>
      term.write("see https://wvlet.org/uni. or file:///etc/passwd")
      view.renderNow()
      val ls = links(m)
      ls.map(_.textContent) shouldBe Seq("https://wvlet.org/uni")
      ls.head.getAttribute("data-uri") shouldBe "https://wvlet.org/uni"
      fireEvent.click(ls.head, ctrlKey = true, metaKey = true)
      opened.toSeq shouldBe Seq("https://wvlet.org/uni")
    }
  }

  test("open the whole URL from any row it wraps across") {
    val (term, view, m, _) = setup()
    val opened             = mutable.ArrayBuffer.empty[String]
    view.onLinkClick(opened += _)
    settle().map { _ =>
      val url = "https://wvlet.org/" + "a" * term.cols
      // The URL arrives in two writes, so its first row is drawn before the rest exists
      term.write(url.take(term.cols + 2))
      view.renderNow()
      term.write(url.drop(term.cols + 2) + " done")
      view.renderNow()
      val ls = links(m)
      ls.size shouldBe 2
      ls.map(_.getAttribute("data-uri")).distinct shouldBe Seq(url)
      fireEvent.click(ls.head, ctrlKey = true, metaKey = true)
      fireEvent.click(ls.last, ctrlKey = true, metaKey = true)
      opened.toSeq shouldBe Seq(url, url)
    }
  }

  test("keep OSC 8 links over URLs found in their text") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write(
        osc8("https://a.example", "https://b.example") + " " +
          osc8("file:///x", "https://c.example")
      )
      view.renderNow()
      links(m).map(_.getAttribute("data-uri")) shouldBe Seq("https://a.example")
    }
  }

  test("show plain URLs as text with noUrlDetection") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val view = TerminalView(term, TerminalViewConfig().noUrlDetection())
    val m    = mount(div(styleAttr -> "width: 400px; height: 200px;", view))
    settle().map { _ =>
      term.write("https://wvlet.org " + osc8("https://wvlet.org", "web"))
      view.renderNow()
      links(m).map(_.textContent) shouldBe Seq("web")
    }
  }

  private def select(row: dom.Element, from: Int, until: Int): dom.Selection =
    val text  = row.firstChild
    val range = dom.document.createRange()
    range.setStart(text, from)
    range.setEnd(text, until)
    val sel = dom.window.getSelection()
    sel.removeAllRanges()
    sel.addRange(range)
    sel

  test("keep the selection when its row redraws") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("hello world")
      view.renderNow()
      val sel = select(m.container.querySelectorAll(".uni-term-row")(0), 6, 11)
      sel.toString shouldBe "world"
      // Moving the cursor redraws the row it left
      term.write("\u001b[2D!")
      view.renderNow()
      rowTexts(m).head shouldBe "hello wor!d"
      sel.toString shouldBe "wor!d"
    }
  }

  private def paneOf(m: Mounted): dom.HTMLElement = m
    .container
    .querySelector(".uni-terminal")
    .asInstanceOf[dom.HTMLElement]

  test("draw every row but those at the ends of the selection while the user drags it") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("hello\r\nsecond\r\nthird")
      view.renderNow()
      val rows = m.container.querySelectorAll(".uni-term-row")
      fireEvent.mouseDown(rows(0))
      val text = rows(0).firstChild
      val sel  = select(rows(0), 0, 4)
      term.write("\u001b[1;6H world\u001b[2;1HSECOND\u001b[3;1Hthird!")
      view.renderNow()
      rowTexts(m).take(3) shouldBe Seq("hello", "SECOND", "third!")
      // The drag goes on from the same text node
      (rows(0).firstChild eq text) shouldBe true
      sel.toString shouldBe "hell"
      fireEvent.mouseUp(dom.window)
      view.renderNow()
      rowTexts(m).take(3) shouldBe Seq("hello world", "SECOND", "third!")
      sel.toString shouldBe "hell"
    }
  }

  test("keep the dragged text in place while output scrolls, then follow the output") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2, scrollbackLines = 8))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      term.write("a1\r\nb1\r\nc1")
      view.renderNow()
      val pane = paneOf(m)
      val top  = pane.scrollTop
      val row  = m.container.querySelectorAll(".uni-term-screen .uni-term-row")(0)
      row.textContent.trim shouldBe "b1"
      fireEvent.mouseDown(row)
      val sel  = select(row, 0, 2)
      val text = row.firstChild
      term.write("\r\nd1")
      view.renderNow()
      // A burst longer than the screen
      term.write((5 to 9).map(i => s"\r\nn${i}").mkString)
      view.renderNow()
      rowTexts(m) shouldBe Seq("a1", "b1", "c1", "d1", "n5", "n6", "n7", "n8", "n9")
      (row.firstChild eq text) shouldBe true
      pane.scrollTop shouldBe top
      fireEvent.mouseUp(dom.window)
      view.renderNow()
      rowTexts(m) shouldBe Seq("a1", "b1", "c1", "d1", "n5", "n6", "n7", "n8", "n9")
      m.container.querySelectorAll(".uni-term-screen .uni-term-row").length shouldBe 2
      sel.toString shouldBe "b1"
      (pane.scrollTop + pane.clientHeight >= pane.scrollHeight - 2) shouldBe true
      // Rows keep matching their lines afterwards, also as the scrollback evicts
      term.write((10 to 13).map(i => s"\r\nn${i}").mkString)
      view.renderNow()
      rowTexts(m) shouldBe
        (4 to 13).map(i =>
          if i == 4 then
            "d1"
          else
            s"n${i}"
        )
      sel.toString shouldBe ""
    }
  }

  test("keep the selection on its text through a resize") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("first\r\n" + "0123456789" * 3)
      view.renderNow()
      val sel = select(m.container.querySelectorAll(".uni-term-row")(1), 8, 25)
      sel.toString shouldBe "89012345678901234"
      Seq((12, 6), (12, 2), (7, 9), (40, 5)).foreach { (cols, rows) =>
        term.resize(cols, rows)
        view.renderNow()
        sel.toString.replaceAll("\\s", "") shouldBe "89012345678901234"
      }
      // Two resizes, and output, before the next frame
      term.resize(9, 3)
      term.write("\r\nmore")
      term.resize(11, 4)
      view.renderNow()
      sel.toString.replaceAll("\\s", "") shouldBe "89012345678901234"
      term.reset()
      view.renderNow()
      sel.toString shouldBe ""
    }
  }

  test("a pane resized during a drag refits on release and keeps the final selection") {
    val (term, view, m, _) = setup()
    val pane               = paneOf(m)
    settle()
      .flatMap { _ =>
        term.write("hello world and more")
        view.renderNow()
        fireEvent.mouseDown(m.container.querySelector(".uni-term-row"))
        select(m.container.querySelector(".uni-term-row"), 0, 3)
        pane.parentElement.asInstanceOf[dom.HTMLElement].style.width = "100px"
        // The resize observer reports in the next frame
        frames(dom.window)
      }
      .flatMap { _ =>
        (term.cols > 20) shouldBe true
        select(m.container.querySelector(".uni-term-row"), 0, 15)
        fireEvent.mouseUp(dom.window)
        frames(dom.window)
      }
      .map { _ =>
        (term.cols < 20) shouldBe true
        dom.window.getSelection().toString.replaceAll("\\s", "") shouldBe "helloworldand"
      }
  }

  test("a burst of output during a drag draws at most a scrollback of rows") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2, scrollbackLines = 8))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      term.write("a")
      view.renderNow()
      fireEvent.mouseDown(m.container.querySelector(".uni-term-row"))
      (1 to 40).foreach { i =>
        term.write(s"\r\nn${i}")
        view.renderNow()
      }
      (rowTexts(m).size <= 10) shouldBe true
      fireEvent.mouseUp(dom.window)
      view.renderNow()
      rowTexts(m) shouldBe (31 to 40).map(i => s"n${i}")
    }
  }

  test("bring the selection back when a program leaves the alternate screen") {
    val (term, view, m, _) = setup()
    val other              = mount(input(id -> "other-field"))
    settle().map { _ =>
      term.write("keep this")
      view.renderNow()
      def row                                = m.container.querySelectorAll(".uni-term-row")(0)
      val sel                                = select(row, 5, 9)
      def alternate(during: => Unit): String =
        term.write("\u001b[?1049h\u001b[Hfull screen")
        view.renderNow()
        sel.toString shouldBe ""
        during
        term.write("\u001b[?1049l")
        view.renderNow()
        sel.toString
      alternate(()) shouldBe "this"
      alternate(term.resize(6, 5)).replaceAll("\\s", "") shouldBe "this"
      // A click on the alternate screen replaces it
      alternate {
        fireEvent.mouseDown(row)
        fireEvent.mouseUp(dom.window)
      } shouldBe ""
      // So does typing elsewhere, and focus stays there
      select(row, 0, 4)
      val field = other.get("#other-field")
      alternate(field.asInstanceOf[dom.HTMLElement].focus()) shouldBe ""
      (dom.document.activeElement eq field) shouldBe true
    }
  }

  test("show the whole URL in the tooltip of a row drawn before the rest arrived") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      val url = "https://wvlet.org/" + "a" * (term.cols * 4)
      term.write(url.take(term.cols * 3))
      view.renderNow()
      term.write(url.drop(term.cols * 3))
      view.renderNow()
      val link = links(m).head
      link.getAttribute("title").endsWith(url) shouldBe false
      link.dispatchEvent(
        dom.MouseEvent(
          "mouseover",
          new dom.MouseEventInit:
            bubbles = true
        )
      )
      link.getAttribute("title").endsWith(s" ${url}") shouldBe true
    }
  }

  test("select, drag, and draw in the window the view is in") {
    val w    = dom.window.open("", "uni-term-test", "popup,width=500,height=300")
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 3))
    val view = TerminalView(term)
    val host = w.document.createElement("div").asInstanceOf[dom.HTMLElement]
    host.style.height = "200px"
    w.document.body.appendChild(host)
    val rendered                              = DomRenderer.renderTo(host, view)
    def fire(t: dom.EventTarget, tpe: String) = t.dispatchEvent(
      js.Dynamic
        .newInstance(w.asInstanceOf[js.Dynamic].MouseEvent)(tpe, js.Dynamic.literal(bubbles = true))
        .asInstanceOf[dom.Event]
    )
    settle()
      .flatMap { _ =>
        term.write("hello window")
        // Drawn by a frame of the popup
        frames(w)
      }
      .map { _ =>
        try
          val row = w.document.querySelector(".uni-term-row")
          row.textContent.trim shouldBe "hello window"
          val range = w.document.createRange()
          range.setStart(row.firstChild, 6)
          range.setEnd(row.firstChild, 12)
          val sel = w.getSelection()
          sel.removeAllRanges()
          sel.addRange(range)
          fire(row, "mousedown")
          term.write("!")
          view.renderNow()
          row.textContent.trim shouldBe "hello window"
          fire(w, "mouseup")
          view.renderNow()
          row.textContent.trim shouldBe "hello window!"
          sel.toString shouldBe "window"
        finally
          rendered.cancel
          w.close()
      }
  }

  test("draw again when a drag moves selected text instead of selecting") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("hello")
      view.renderNow()
      val pane = m.container.querySelector(".uni-terminal")
      fireEvent.mouseDown(m.container.querySelectorAll(".uni-term-row")(0))
      pane.dispatchEvent(
        dom.Event(
          "dragstart",
          new dom.EventInit:
            bubbles = true
        )
      )
      term.write(" world")
      view.renderNow()
      rowTexts(m).head shouldBe "hello world"
    }
  }

  test("update the rest of a wrapped URL when its first row changes") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("https://wvlet.org/" + "a" * term.cols)
      view.renderNow()
      links(m).size shouldBe 2
      // Overwrite the scheme on the first row only
      term.write("\u001b[1;1Hxxxxx")
      view.renderNow()
      links(m) shouldBe Seq.empty
    }
  }

  test("move the selection with its text as output scrolls") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("first line\r\nsecond")
      view.renderNow()
      val screenRow = m.container.querySelectorAll(".uni-term-screen .uni-term-row")(1)
      val sel       = select(screenRow, 0, 6)
      sel.toString shouldBe "second"
      term.write("\r\n" * (term.rows + 2) + "last")
      view.renderNow()
      sel.toString shouldBe "second"
      sel
        .anchorNode
        .parentNode
        .asInstanceOf[dom.Element]
        .closest(".uni-term-scrollback") shouldNotBe null
    }
  }

  test("drop the selection when its line leaves the scrollback") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2, scrollbackLines = 2))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      term.write("old")
      view.renderNow()
      val sel = select(m.container.querySelectorAll(".uni-term-row")(0), 0, 3)
      sel.toString shouldBe "old"
      term.write("\r\n" * 8 + "new")
      view.renderNow()
      sel.toString shouldBe ""
    }
  }

  test("show the open affordance while the modifier is held") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      val pane = m.container.querySelector(".uni-terminal")
      fireEvent.mouseMove(pane, ctrlKey = true, metaKey = true)
      pane.classList.contains("uni-term-link-mod") shouldBe true
      fireEvent.mouseMove(pane)
      pane.classList.contains("uni-term-link-mod") shouldBe false
    }
  }

  test("draw block and line characters to fill the cell") {
    TerminalGlyphs.css('A'.toInt, 8, 16) shouldBe ""
    TerminalGlyphs.css(0x256d, 8, 16) shouldBe "" // rounded corners keep the font glyph
    val full = TerminalGlyphs.css(0x2588, 8, 16)
    full shouldContain "width: 8.00px; height: 16.00px"
    full shouldContain "background-size: 8.00px 16.00px"
    // Upper left, upper right, and lower left quadrants
    TerminalGlyphs.css(0x259b, 8, 16).split("linear-gradient").length shouldBe 4
    TerminalGlyphs.css(0x2591, 8, 16) shouldContain "currentColor 25%"
    // A horizontal line spans the cell at its vertical center
    TerminalGlyphs.css(0x2500, 8, 16) shouldContain "background-position: 0.00px 8.00px"
  }

  test("keep drawn block characters as text for copying") {
    val (term, view, m, _) = setup()
    settle().map { _ =>
      term.write("a\u2590\u259b\u2588b")
      view.renderNow()
      rowTexts(m).head shouldBe "a\u2590\u259b\u2588b"
      val spans  = m.container.querySelectorAll(".uni-term-row span")
      val blocks = (0 until spans.length)
        .map(i => spans(i).asInstanceOf[dom.HTMLElement])
        .filter(_.style.display == "inline-block")
      blocks.map(_.textContent) shouldBe Seq("\u2590", "\u259b", "\u2588")
      val row = m.container.querySelector(".uni-term-row").asInstanceOf[dom.HTMLElement]
      blocks.forall(_.getBoundingClientRect().height == row.getBoundingClientRect().height) shouldBe
        true
    }
  }

  test("mark prompts by exit code, also after they scrolled into the scrollback") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 44px;", view))
    settle().map { _ =>
      val prompt = "\u001b]133;A\u0007$ \u001b]133;B\u0007"
      term.write(prompt + "seq 3\r\n\u001b]133;C\u00071\r\n2\r\n3\r\n")
      view.renderNow()
      // The prompt scrolled off before the command finished
      m.container.querySelectorAll(".uni-term-scrollback .uni-term-prompt").length shouldBe 1
      m.container.querySelectorAll(".uni-term-failed").length shouldBe 0
      term.write("\u001b]133;D;1\u0007" + prompt)
      view.renderNow()
      m.container.querySelectorAll(".uni-term-scrollback .uni-term-failed").length shouldBe 1
      m.container.querySelectorAll(".uni-term-prompt").length shouldBe 2
    }
  }

  test("scroll between prompts") {
    val term = TerminalEmulator(TerminalConfig(cols = 20, rows = 2))
    val view = TerminalView(term)
    val m    = mount(div(styleAttr -> "width: 400px; height: 60px;", view))
    settle().map { _ =>
      val prompt = "\u001b]133;A\u0007$ \u001b]133;B\u0007"
      val out    = (1 to 10).map(i => s"${i}\r\n").mkString
      term.write(prompt + s"a\r\n\u001b]133;C\u0007${out}\u001b]133;D;0\u0007" + prompt)
      view.renderNow()
      val pane   = m.container.querySelector(".uni-terminal").asInstanceOf[dom.HTMLElement]
      val bottom = pane.scrollTop
      (bottom > 0) shouldBe true
      view.scrollToPreviousPrompt() shouldBe true
      pane.scrollTop shouldBe 0.0
      view.scrollToPreviousPrompt() shouldBe false
      view.scrollToNextPrompt() shouldBe true
      (pane.scrollTop > 0) shouldBe true
    }
  }

  test("a program that asks for the background gets the current theme's") {
    val term    = TerminalEmulator()
    val view    = TerminalView(term)
    val replies = StringBuilder()
    term.onData(replies.append(_))
    view.setTheme(TerminalTheme.uniLight)
    term.write("\u001b]11;?\u0007")
    replies.result() shouldContain "rgb:fbfb/fdfd/fdfd"
  }

end TerminalViewTest
