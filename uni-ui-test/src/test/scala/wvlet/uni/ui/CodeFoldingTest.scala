/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.RxElement
import wvlet.uni.dom.all.{div, style}
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.text.syntax.{HoverInfo, Language, LanguageSupport}

import java.util.concurrent.TimeUnit

import scala.language.implicitConversions
import scala.scalajs.js

/** Closing blocks of a read-only CodeEditor */
class CodeFoldingTest extends DomTestSupport:

  // Layout checks need uni-ui.css; other test classes share the page, so remove it afterwards
  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private val mac = dom.window.navigator.platform.toUpperCase.contains("MAC")

  // Blocks: 1-6, 2-4, 7-9, 8-8
  private val code =
    """def f(a) {
      |  if (a) {
      |    one(a)
      |    two(a)
      |  }
      |  three(a)
      |}
      |def g(b) {
      |  four(b)
      |}""".stripMargin

  private def docLines(from: Int, to: Int): String = code
    .split("\n")
    .slice(from - 1, to)
    .mkString("\n")

  private def input(m: Mounted): dom.html.TextArea = m
    .get(".uni-code-input")
    .asInstanceOf[dom.html.TextArea]

  private def elements(m: Mounted, selector: String): Seq[dom.HTMLElement] =
    val es = m.container.querySelectorAll(selector)
    (0 until es.length).map(es(_).asInstanceOf[dom.HTMLElement])

  private def shown(m: Mounted): String = elements(m, ".uni-code-line")
    .map(_.textContent)
    .mkString("\n")

  /** The line numbers of the gutter, as the browser counts them */
  private def numbers(m: Mounted): Seq[Int] =
    def valueOf(e: dom.Element, property: String): Option[Int] = dom
      .window
      .getComputedStyle(e)
      .getPropertyValue(property)
      .split(" ")
      .lift(1)
      .map(_.toInt)
    var n = valueOf(m.get(".uni-code-gutter-inner"), "counter-reset").get
    elements(m, ".uni-code-gutter-row").map { r =>
      n = valueOf(r, "counter-set").getOrElse(n + 1)
      n
    }

  private def arrows(m: Mounted): Map[Int, String] =
    numbers(m)
      .zip(elements(m, ".uni-code-fold-slot").map(_.getAttribute("data-fold")))
      .filter(_._2 != null)
      .toMap

  private def arrow(m: Mounted, line: Int): dom.HTMLElement =
    elements(m, ".uni-code-fold-slot")(numbers(m).indexOf(line))

  private def foldKey(m: Mounted, code: String, all: Boolean = false): Unit =
    fireEvent.keyDown(
      input(m),
      "",
      code,
      ctrlKey = !mac,
      shiftKey = !mac || all,
      altKey = mac || all,
      metaKey = mac
    ): Unit

  private def boxed(editor: RxElement): Mounted = mount(
    div(style := "width: 400px; height: 300px;", editor)
  )

  private def editorOf(text: wvlet.uni.rx.RxVar[String]): CodeEditor = CodeEditor(text)
    .withLanguage(Language.javascript)
    .withLineNumbers()
    .withReadOnly(true)
    .withFolding()

  /** The drawn lines, the gutter, and the text area have the same lines at the same places */
  private def checkLayout(m: Mounted, text: String): Unit =
    val doc = text.split("\n", -1)
    val ta  = input(m)
    val ls  = elements(m, ".uni-code-line")
    val gs  = elements(m, ".uni-code-gutter-row")
    val ns  = numbers(m)
    ns.size shouldBe ls.size
    ls.map(_.textContent) shouldBe ns.map(n => doc(n - 1))
    ls.zip(gs)
      .foreach { (l, g) =>
        (math.abs(l.getBoundingClientRect().top - g.getBoundingClientRect().top) < 0.6) shouldBe
          true
      }
    val overlay = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
    (math.abs(math.max(overlay.offsetHeight, ta.clientHeight) - ta.scrollHeight) <= 1) shouldBe true

  test("arrows close and open blocks, and the app's text stays as it is") {
    val text   = Rx.variable(code)
    var writes = 0
    val m      = boxed(editorOf(text).onChange(_ => writes += 1))
    val seen   = scala.collection.mutable.ArrayBuffer.empty[String]
    val sub    = text.run(seen += _)
    settle().map { _ =>
      arrows(m) shouldBe Map(1 -> "open", 2 -> "open", 8 -> "open")
      fireEvent.click(arrow(m, 2))
      shown(m) shouldBe s"${docLines(1, 2)}\n${docLines(5, 10)}"
      input(m).value shouldBe shown(m)
      numbers(m) shouldBe Seq(1, 2, 5, 6, 7, 8, 9, 10)
      arrows(m) shouldBe Map(1 -> "open", 2 -> "closed", 8 -> "open")
      elements(m, ".uni-code-fold-badge").size shouldBe 1
      checkLayout(m, code)
      // A block around it, and back: the inner one is still closed
      fireEvent.click(arrow(m, 1))
      numbers(m) shouldBe Seq(1, 7, 8, 9, 10)
      fireEvent.click(arrow(m, 1))
      numbers(m) shouldBe Seq(1, 2, 5, 6, 7, 8, 9, 10)
      fireEvent.click(arrow(m, 2))
      shown(m) shouldBe code
      input(m).value shouldBe code
      numbers(m) shouldBe (1 to 10)
      elements(m, ".uni-code-fold-badge") shouldBe Seq.empty
      sub.cancel
      seen.toSeq shouldBe Seq(code)
      writes shouldBe 0
    }
  }

  test("an input event that a script sends doesn't put the shown lines into the text") {
    val text = Rx.variable(code)
    val m    = boxed(editorOf(text))
    settle().map { _ =>
      fireEvent.click(arrow(m, 1))
      input(m).value = "x"
      input(m).dispatchEvent(
        dom.Event(
          "input",
          new dom.EventInit:
            bubbles = true
        )
      )
      text.get shouldBe code
      input(m).value shouldBe shown(m)
    }
  }

  test("only read-only editors with folding show arrows, and an editable one shows every line") {
    val text     = Rx.variable(code)
    val readOnly = Rx.variable(true)
    val m        = boxed(editorOf(text).withReadOnly(readOnly))
    val plain    = boxed(CodeEditor(text).withReadOnly(true))
    settle().map { _ =>
      elements(plain, ".uni-code-fold-slot") shouldBe Seq.empty
      fireEvent.click(arrow(m, 1))
      val ta = input(m)
      ta.focus()
      ta.setSelectionRange(ta.value.indexOf("four"), ta.value.indexOf("four"))
      // The text area has the whole text by the time it takes edits
      var atSwitch = ""
      val sub      = readOnly.run(r =>
        if !r then
          atSwitch = ta.value
      )
      readOnly := false
      sub.cancel
      atSwitch shouldBe code
      ta.readOnly shouldBe false
      ta.selectionStart shouldBe code.indexOf("four")
      arrows(m) shouldBe Map.empty
      dom.window.getComputedStyle(m.get(".uni-code-fold-slot")).display shouldBe "none"
      foldKey(m, "BracketLeft")
      shown(m) shouldBe code
      dom.document.execCommand("insertText", false, "x")
      text.get shouldBe code.replace("four", "xfour")
      readOnly := true
      arrows(m).keySet shouldBe Set(1, 2, 8)
      shown(m) shouldBe text.get
    }
  }

  test("keys close the block at the cursor, then the one around it, and all blocks") {
    val text   = Rx.variable(code)
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      val ta = input(m)
      ta.focus()
      val at = code.indexOf("two") + 1
      ta.setSelectionRange(at, at)
      foldKey(m, "BracketLeft")
      numbers(m) shouldBe Seq(1, 2, 5, 6, 7, 8, 9, 10)
      // The cursor moves out of the hidden lines
      editor.cursor shouldBe TextPosition(2, 11)
      m.get(".uni-code-sr").textContent shouldBe "Folded, 2 lines hidden"
      foldKey(m, "BracketLeft")
      numbers(m) shouldBe Seq(1, 7, 8, 9, 10)
      foldKey(m, "BracketRight")
      numbers(m) shouldBe Seq(1, 2, 5, 6, 7, 8, 9, 10)
      foldKey(m, "BracketLeft", all = true)
      numbers(m) shouldBe Seq(1, 7, 8, 10)
      foldKey(m, "BracketRight", all = true)
      shown(m) shouldBe code
      editor.foldAll()
      numbers(m) shouldBe Seq(1, 7, 8, 10)
      editor.unfoldAll()
      shown(m) shouldBe code
    }
  }

  test("a click on the badge opens the block, and a click on the text doesn't") {
    val text = Rx.variable(code)
    val m    = boxed(editorOf(text))
    settle().map { _ =>
      fireEvent.click(arrow(m, 2))
      val badge = m.get(".uni-code-fold-badge").getBoundingClientRect()
      def mouse(event: String, x: Double): Unit = input(m).dispatchEvent(
        dom.MouseEvent(
          event,
          new dom.MouseEventInit:
            clientX = x
            clientY = badge.top + badge.height / 2
            bubbles = true
        )
      )
      val onText  = badge.left - 12
      val onBadge = badge.left + badge.width / 2
      mouse("mousedown", onText)
      mouse("click", onText)
      // A drag from the text to the badge
      mouse("mousedown", onText)
      mouse("click", onBadge)
      numbers(m).size shouldBe 8
      input(m).setSelectionRange(0, input(m).value.length)
      mouse("mousedown", onBadge)
      mouse("click", onBadge)
      shown(m) shouldBe code
    }
  }

  test("cursor, selected text, and copy work on the whole text") {
    val text                   = Rx.variable(code)
    val editor                 = editorOf(text)
    val m                      = boxed(editor)
    def copied: Option[String] =
      val data  = js.Dynamic.newInstance(js.Dynamic.global.DataTransfer)()
      val event =
        js.Dynamic
          .newInstance(js.Dynamic.global.ClipboardEvent)(
            "copy",
            js.Dynamic.literal(clipboardData = data, bubbles = true, cancelable = true)
          )
      // Without a handler, the browser copies the selection itself
      Option.when(!input(m).dispatchEvent(event.asInstanceOf[dom.Event]))(
        data.getData("text/plain").toString
      )
    settle().map { _ =>
      val ta = input(m)
      ta.focus()
      ta.setSelectionRange(0, 3)
      copied shouldBe None
      fireEvent.click(arrow(m, 1))
      editor.selectedText shouldBe "def"
      ta.setSelectionRange(ta.value.indexOf("four"), ta.value.indexOf("four"))
      editor.cursor shouldBe TextPosition(9, 3)
      // Across the closed block
      ta.setSelectionRange(4, ta.value.indexOf("four"))
      editor.selectedText shouldBe code.substring(4, code.indexOf("four"))
      copied shouldBe Some(editor.selectedText)
      // Its first line only
      ta.setSelectionRange(4, 10)
      copied shouldBe Some("f(a) {")
      ta.setSelectionRange(0, ta.value.length)
      copied shouldBe Some(code)
      // The selection stays with its text
      ta.setSelectionRange(ta.value.indexOf("four"), ta.value.indexOf("(b)\n}"))
      val selected = editor.selectedText
      fireEvent.click(arrow(m, 1))
      editor.selectedText shouldBe selected
    }
  }

  test("select all takes the lines hidden at the end of the text") {
    val text   = Rx.variable("a:\n  b: 1\nc:\n  d: 1\n  e: 2")
    val editor = editorOf(text).withLanguage(Language.yaml)
    val m      = boxed(editor)
    settle().map { _ =>
      editor.foldAll()
      val ta = input(m)
      ta.value shouldBe "a:\nc:"
      ta.setSelectionRange(0, ta.value.length)
      editor.selectedText shouldBe text.get
      // A word of the last line is only that word
      ta.setSelectionRange(4, 5)
      editor.selectedText shouldBe ":"
    }
  }

  test("find counts hidden matches, and stepping to one, revealLine, and F8 open its blocks") {
    val text    = Rx.variable(code)
    var clicked = -1
    val editor  = editorOf(text)
      .withMarkers(Rx.const(Seq(LineMarker(4, "error", "bad", clickable = true))))
      .onMarkerClick(clicked = _)
    val m = boxed(editor)
    settle().map { _ =>
      val ta = input(m)
      ta.focus()
      fireEvent.click(arrow(m, 2))
      fireEvent.click(arrow(m, 1))
      elements(m, ".uni-code-marker") shouldBe Seq.empty
      ta.setSelectionRange(0, 0)
      fireEvent.keyDown(ta, "f", "KeyF", ctrlKey = !mac, metaKey = mac)
      val query = m.get(".uni-code-find-input").asInstanceOf[dom.html.Input]
      fireEvent.input(query, "a")
      def count = m.get(".uni-code-find-count").textContent
      count shouldBe "1 of 5"
      numbers(m) shouldBe Seq(1, 7, 8, 9, 10)
      elements(m, ".uni-code-find-match[data-state]").size shouldBe 1
      fireEvent.keyDown(query, "Enter")
      fireEvent.keyDown(query, "Enter")
      count shouldBe "3 of 5"
      shown(m) shouldBe code
      editor.cursor shouldBe TextPosition(3, 9)
      editor.selectedText shouldBe "a"
      elements(m, ".uni-code-find-match[data-state]").size shouldBe 5
      fireEvent.keyDown(query, "Escape")

      editor.foldAll()
      editor.revealLine(4)
      numbers(m) shouldBe Seq(1, 2, 3, 4, 5, 6, 7, 8, 10)
      editor.selectedText shouldBe "    two(a)"

      editor.foldAll()
      fireEvent.keyDown(ta, "F8")
      editor.cursor.line shouldBe 4
      m.get(".uni-code-sr").textContent shouldBe "bad"
      val marker = m.get(".uni-code-marker")
      (
        marker.closest(".uni-code-gutter-row") eq
          elements(m, ".uni-code-gutter-row")(numbers(m).indexOf(4))
      ) shouldBe true
      fireEvent.click(marker)
      clicked shouldBe 0
    }
  }

  test("bracket matching and hover work across a closed block") {
    var asked   = ("", -1)
    val support =
      new LanguageSupport:
        override def hover(text: String, offset: Int) =
          asked = (text, offset)
          Rx.const(Some(HoverInfo("four").withRange(offset, offset + 1)))
    val text = Rx.variable(code)
    val m    = boxed(editorOf(text).withLanguage(Language.javascript.withSupport(support)))
    settle().flatMap { _ =>
      fireEvent.click(arrow(m, 1))
      val ta = input(m)
      ta.focus()
      ta.setSelectionRange(10, 10)
      dom.document.dispatchEvent(dom.Event("selectionchange"))
      val lines   = elements(m, ".uni-code-line").map(_.getBoundingClientRect())
      val matches = elements(m, ".uni-code-bracket-match[data-state=visible]").map(
        _.getBoundingClientRect()
      )
      matches.size shouldBe 2
      matches
        .zip(lines)
        .foreach((b, l) => (b.top >= l.top - 1 && b.bottom <= l.bottom + 1) shouldBe true)
      // On `four`, the first word of the fourth shown line
      val word = elements(m, ".uni-code-line")(3).querySelector("span").getBoundingClientRect()
      fireEvent.mouseMove(ta, word.left + 2, word.top + 5)
      Rx.delay(400, TimeUnit.MILLISECONDS)
        .map { _ =>
          asked shouldBe (code, code.indexOf("four"))
          val card = dom.document.querySelector(".uni-code-hover-card")
          card.getAttribute("data-state") shouldBe "open"
          (math.abs(card.getBoundingClientRect().left - word.left) < 2) shouldBe true
        }
    }
  }

  test("a closed block follows changes of the text, and opens when its first line changes") {
    val text   = Rx.variable(code)
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      fireEvent.click(arrow(m, 8))
      text := s"// new\n${code}"
      text := s"${text.get}\nend()"
      arrows(m)(9) shouldBe "closed"
      checkLayout(m, text.get)
      input(m).value shouldBe shown(m)
      // More lines in the block hide too
      text := text.get.replace("  four(b)\n", "  four(b)\n  five(b)\n")
      arrows(m)(9) shouldBe "closed"
      numbers(m).takeRight(3) shouldBe Seq(9, 12, 13)
      checkLayout(m, text.get)
      text := text.get.replace("def g(b)", "def h(b)")
      arrows(m)(9) shouldBe "open"
      shown(m) shouldBe text.get
      input(m).value shouldBe text.get
      editor.foldAll()
      text := "a"
      shown(m) shouldBe "a"
      input(m).value shouldBe "a"
      text := ""
      input(m).value shouldBe ""
    }
  }

  test("a block that a change empties loses its badge") {
    val text = Rx.variable("a {\n b\n}")
    val m    = boxed(editorOf(text))
    settle().map { _ =>
      fireEvent.click(arrow(m, 1))
      text := "a {\n}"
      elements(m, ".uni-code-fold-badge") shouldBe Seq.empty
      shown(m) shouldBe text.get
    }
  }

  test("offsets are right for a text with CRLF line ends") {
    val text   = Rx.variable("")
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      text := "a {\r\n b\r\n}\r\nfoo"
      fireEvent.click(arrow(m, 1))
      val ta = input(m)
      ta.value shouldBe "a {\n}\nfoo"
      ta.setSelectionRange(6, 9)
      editor.selectedText shouldBe "foo"
      editor.cursor shouldBe TextPosition(4, 1)
      text.get shouldBe "a {\r\n b\r\n}\r\nfoo"
    }
  }

  test("closing and opening all blocks keeps the first line in view when the cursor isn't") {
    val text   = Rx.variable((1 to 300).map(i => s"f${i} {\n  a\n  b\n}").mkString("\n"))
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      val ta = input(m)
      ta.setSelectionRange(0, 0)
      def firstInView: Int =
        val top = ta.getBoundingClientRect().top
        val i = elements(m, ".uni-code-line").indexWhere(_.getBoundingClientRect().bottom > top + 1)
        numbers(m)(i)
      ta.scrollTop = ta.scrollHeight / 2
      ta.dispatchEvent(dom.Event("scroll"))
      val block = (firstInView - 1) / 4
      editor.foldAll()
      (firstInView - 1) / 4 shouldBe block
      editor.unfoldAll()
      (firstInView - 1) / 4 shouldBe block
    }
  }

  test("typing a find query opens no block, and Enter opens the one of the current match") {
    val text   = Rx.variable(code)
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      editor.foldAll()
      val closed = numbers(m)
      input(m).focus()
      fireEvent.keyDown(input(m), "f", "KeyF", ctrlKey = !mac, metaKey = mac)
      val query = m.get(".uni-code-find-input").asInstanceOf[dom.html.Input]
      def count = m.get(".uni-code-find-count").textContent
      fireEvent.input(query, "two")
      count shouldBe "1 of 1"
      numbers(m) shouldBe closed
      fireEvent.keyDown(query, "Enter")
      count shouldBe "1 of 1"
      numbers(m) shouldBe Seq(1, 2, 3, 4, 5, 6, 7, 8, 10)
      editor.selectedText shouldBe "two"
    }
  }

  test("a click on an arrow lets the keys go on with its block") {
    val text   = Rx.variable(code)
    val editor = editorOf(text)
    val m      = boxed(editor)
    settle().map { _ =>
      fireEvent.click(arrow(m, 2))
      (dom.document.activeElement eq input(m)) shouldBe true
      editor.cursor shouldBe TextPosition(2, 11)
      m.get(".uni-code-sr").textContent shouldBe "Folded, 2 lines hidden"
      foldKey(m, "BracketRight")
      shown(m) shouldBe code
    }
  }

  test("a new language keeps the blocks that it has too") {
    val text     = Rx.variable("a {\nb\n}\nc\n  d")
    val language = Rx.variable(Language.javascript)
    val m        = boxed(editorOf(text).withLanguage(language))
    settle().map { _ =>
      fireEvent.click(arrow(m, 1))
      fireEvent.click(arrow(m, 4))
      numbers(m) shouldBe Seq(1, 3, 4)
      // Without brackets
      language := Language.plainText
      arrows(m) shouldBe Map(4 -> "closed")
      numbers(m) shouldBe Seq(1, 2, 3, 4)
    }
  }

  Seq(false, true).foreach { wrapped =>
    test(s"closing blocks of a long text keeps lines in place (word wrap: ${wrapped})") {
      val text = Rx.variable(
        (1 to 1000).map(i => s"f${i}(a) {\n  one ${"name " * (i % 30)}\n  two\n}").mkString("\n")
      )
      val base   = editorOf(text)
      val editor =
        if wrapped then
          base.withWordWrap()
        else
          base
      val m                        = boxed(editor)
      def topOf(line: Int): Double =
        elements(m, ".uni-code-gutter-row")(numbers(m).indexOf(line)).getBoundingClientRect().top
      // The blocks come after the last slice of tokens
      def blocksFound(tries: Int = 250): Rx[Unit] =
        if arrows(m).nonEmpty then
          Rx.single(())
        else
          tries > 0 shouldBe true
          Rx.delay(20, TimeUnit.MILLISECONDS).flatMap(_ => blocksFound(tries - 1))
      settle()
        .flatMap(_ => blocksFound())
        .map { _ =>
          val ta = input(m)
          editor.revealLine(2001)
          checkLayout(m, text.get)
          val top = topOf(2001)
          fireEvent.click(arrow(m, 2001))
          (math.abs(topOf(2001) - top) < 1.5) shouldBe true
          checkLayout(m, text.get)
          editor.foldAll()
          checkLayout(m, text.get)
          ta.scrollHeight < 2100 * 25 shouldBe true
          Seq(0.5, 1.0, 0.0, 0.3).foreach { at =>
            ta.scrollTop = ta.scrollHeight * at
            ta.dispatchEvent(dom.Event("scroll"))
            checkLayout(m, text.get)
          }
          editor.revealLine(3003)
          editor.cursor.line shouldBe 3003
          checkLayout(m, text.get)
          editor.unfoldAll()
          checkLayout(m, text.get)
          input(m).value shouldBe text.get
        }
    }
  }

  test("auto height follows the shown lines") {
    val text   = Rx.variable(code)
    val editor = editorOf(text).withAutoHeight(20, 1000)
    val m      = mount(editor)
    settle().map { _ =>
      val root    = m.get(".uni-code-editor")
      val all     = root.getBoundingClientRect().height
      val oneLine = m.get(".uni-code-line").getBoundingClientRect().height
      editor.foldAll()
      (math.abs(all - root.getBoundingClientRect().height - 6 * oneLine) < 1) shouldBe true
      editor.unfoldAll()
      root.getBoundingClientRect().height shouldBe all
    }
  }

end CodeFoldingTest
