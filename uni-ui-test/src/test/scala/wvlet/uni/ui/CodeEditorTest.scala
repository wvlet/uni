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
import wvlet.uni.dom.all.{div, style}
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.text.syntax.Language

import scala.language.implicitConversions

class CodeEditorTest extends DomTestSupport:

  // Layout checks need uni-ui.css; other test classes share the page, so remove it afterwards
  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  private def editorOf(m: Mounted): dom.html.TextArea = m
    .get(".uni-code-input")
    .asInstanceOf[dom.html.TextArea]

  private def lineHtml(m: Mounted): Seq[String] =
    val ls = m.container.querySelectorAll(".uni-code-line")
    (0 until ls.length).map(i => ls(i).asInstanceOf[dom.Element].innerHTML)

  private def typeKey(
      ta: dom.html.TextArea,
      key: String,
      code: String = "",
      shift: Boolean = false,
      ctrl: Boolean = false,
      meta: Boolean = false
  ): Unit =
    // Untrusted key events insert nothing, so insert printable keys the way the browser would
    if fireEvent.keyDown(ta, key, code, ctrlKey = ctrl, shiftKey = shift, metaKey = meta) &&
      key.length == 1 && !ctrl && !meta
    then
      dom.document.execCommand("insertText", false, key)

  test("colors the text by language and follows app writes") {
    val text = Rx.variable("select 1")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      lineHtml(m) shouldBe
        Seq(
          "<span class=\"uni-code-keyword\">select</span> <span class=\"uni-code-number\">1</span>"
        )
      text := "-- a\nfrom t"
      lineHtml(m) shouldBe
        Seq(
          "<span class=\"uni-code-comment\">-- a</span>",
          "<span class=\"uni-code-keyword\">from</span> <span class=\"uni-code-identifier\">t</span>"
        )
    }
  }

  test("typing updates the text and re-colors only through the input") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      "where".foreach(c => typeKey(ta, c.toString))
      text.get shouldBe "where"
      lineHtml(m) shouldBe Seq("<span class=\"uni-code-keyword\">where</span>")
    }
  }

  test("a block comment re-colors the following lines and stops when the state settles") {
    val text = Rx.variable("a\nb\nc")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      text := "/* a\nb\nc"
      lineHtml(m).forall(_.contains("uni-code-comment")) shouldBe true
      text := "/* a */\nb\nc"
      lineHtml(m).drop(1).exists(_.contains("uni-code-comment")) shouldBe false
    }
  }

  test("brackets and quotes close, Enter keeps the indent, and undo reverts a helper edit") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "(")
      text.get shouldBe "()"
      ta.selectionStart shouldBe 1
      typeKey(ta, "'")
      text.get shouldBe "('')"
      typeKey(ta, "x")
      typeKey(ta, "'")
      text.get shouldBe "('x')"
      typeKey(ta, ")")
      text.get shouldBe "('x')"
      ta.selectionStart shouldBe 5
      // Undo takes back the typed x as one step, keeping the editor's own edits before it
      dom.document.execCommand("undo")
      text.get shouldBe "('')"
    }
  }

  test("Enter between brackets opens an indented line") {
    val text = Rx.variable("  f()")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(4, 4)
      typeKey(ta, "Enter")
      text.get shouldBe "  f(\n    \n  )"
      ta.selectionStart shouldBe 9
    }
  }

  test("Tab indents, Shift-Tab outdents, and Esc then Tab leaves the editor") {
    val text = Rx.variable("a\nb")
    val m    = mount(CodeEditor(text))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(0, 3)
      typeKey(ta, "Tab")
      text.get shouldBe "  a\n  b"
      typeKey(ta, "Tab", shift = true)
      text.get shouldBe "a\nb"
      fireEvent.keyDown(ta, "Escape")
      // Not handled, so the browser moves focus
      fireEvent.keyDown(ta, "Tab") shouldBe true
    }
  }

  test("Mod-/ comments lines out and back in") {
    val text = Rx.variable("select 1\n  from t")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(0, text.get.length)
      typeKey(ta, "/", ctrl = true, meta = true)
      // One of ctrl or meta is Mod on this platform; the helper accepts either
      text.get shouldBe "-- select 1\n  -- from t"
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "select 1\n  from t"
    }
  }

  test("key bindings run actions, including chords, in read-only editors too") {
    var ran  = Seq.empty[String]
    val text = Rx.variable("select 1")
    val m    = mount(
      CodeEditor(text)
        .withReadOnly(true)
        .withKeyBinding("Ctrl-Enter", () => ran :+= "run")
        .withKeyBinding("Ctrl-J Ctrl-D", () => ran :+= "describe")
    )
    settle().map { _ =>
      val ta = editorOf(m)
      fireEvent.keyDown(ta, "Enter", ctrlKey = true) shouldBe false
      fireEvent.keyDown(ta, "j", "KeyJ", ctrlKey = true) shouldBe false
      fireEvent.keyDown(ta, "d", "KeyD", ctrlKey = true) shouldBe false
      ran shouldBe Seq("run", "describe")
      ta.readOnly shouldBe true
    }
  }

  test("markers move with their line, show a message, and report clicks by index") {
    var clicked = Seq.empty[Int]
    val text    = Rx.variable("a\nb\nc")
    val markers = Rx.variable(
      Seq(LineMarker(2, "error", "bad b", clickable = true), LineMarker(3, "success"))
    )
    val m = mount(
      CodeEditor(text).withLineNumbers().withMarkers(markers).onMarkerClick(i => clicked :+= i)
    )
    settle().map { _ =>
      def markerRows: Seq[Int] =
        val rows = m.container.querySelectorAll(".uni-code-gutter-row")
        (0 until rows.length).filter(i =>
          rows(i).asInstanceOf[dom.Element].querySelector(".uni-code-marker") != null
        )
      markerRows shouldBe Seq(1, 2)
      text := "new\na\nb\nc"
      markerRows shouldBe Seq(2, 3)
      val mk = m.get(".uni-code-marker--error")
      fireEvent.mouseOver(mk)
      val card = dom.document.body.querySelector(":scope > .uni-code-hover")
      card.getAttribute("data-state") shouldBe "open"
      card.textContent shouldBe "bad b"
      fireEvent.click(mk)
      fireEvent.click(m.get(".uni-code-marker--success"))
      clicked shouldBe Seq(0)
      m.container.querySelectorAll(".uni-code-gutter-row .uni-code-line-number").length shouldBe 4
      // A press on the gutter keeps focus in the text, so key bindings keep working
      editorOf(m).focus()
      fireEvent.mouseDown(mk) shouldBe false
    }
  }

  test("cursor, selected text, and revealLine") {
    val text = Rx.variable("select 1\nfrom t\nwhere x")
    val ed   = CodeEditor(text)
    val m    = mount(ed)
    settle().map { _ =>
      val ta = editorOf(m)
      ta.setSelectionRange(11, 15)
      ed.cursor shouldBe TextPosition(2, 3)
      ed.selectedText shouldBe "om t"
      ed.revealLine(3)
      ed.selectedText shouldBe "where x"
      dom.document.activeElement shouldBe ta
    }
  }

  test("auto height follows the line count between min and max") {
    val text = Rx.variable("a")
    val m    = mount(CodeEditor(text).withAutoHeight(40, 120))
    settle().map { _ =>
      val root = m.get(".uni-code-editor").asInstanceOf[dom.HTMLElement]
      val one  = root.getBoundingClientRect().height
      text := (1 to 3).map(_.toString).mkString("\n")
      val three = root.getBoundingClientRect().height
      (three > one) shouldBe true
      text := (1 to 50).map(_.toString).mkString("\n")
      root.getBoundingClientRect().height shouldBe 120.0
    }
  }

  test("the overlay lines up with the textarea's text") {
    val text = Rx.variable("select a, b\nfrom t")
    val m    = mount(
      div(style := "width: 300px; height: 120px;", CodeEditor(text).withLanguage(Language.sql))
    )
    settle().map { _ =>
      val ta = editorOf(m)
      val ov = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
      val a  = ta.getBoundingClientRect()
      val o  = ov.getBoundingClientRect()
      o.left shouldBe a.left
      o.top shouldBe a.top
      dom.window.getComputedStyle(ta).lineHeight shouldBe dom.window.getComputedStyle(ov).lineHeight
      dom.window.getComputedStyle(ta).fontFamily shouldBe dom.window.getComputedStyle(ov).fontFamily
    }
  }

  test("with word wrap, the colored lines wrap like the textarea") {
    val long = (1 to 40).map(i => s"word${i}").mkString(" ")
    val text = Rx.variable(
      Seq.fill(5)(s"\"${long}\": \"https://example.com/${long}\"").mkString("\n")
    )
    val m = mount(
      div(
        style := "width: 320px; height: 200px;",
        CodeEditor(text).withLanguage(Language.json).withWordWrap().withLineNumbers()
      )
    )
    settle().map { _ =>
      val ta = editorOf(m)
      val ov = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
      ov.offsetHeight shouldBe ta.scrollHeight
      val rows  = m.container.querySelectorAll(".uni-code-gutter-row")
      val lines = m.container.querySelectorAll(".uni-code-line")
      (0 until lines.length).foreach { i =>
        rows(i).asInstanceOf[dom.HTMLElement].offsetHeight shouldBe
          lines(i).asInstanceOf[dom.HTMLElement].offsetHeight
      }
    }
  }

  test("Mod-/ and Shift-Tab keep a collapsed caret on its line") {
    val text = Rx.variable("  select 1")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(5, 5)
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "  -- select 1"
      ta.selectionStart shouldBe 8
      ta.selectionEnd shouldBe 8
      typeKey(ta, "Tab", shift = true)
      text.get shouldBe "-- select 1"
      ta.selectionStart shouldBe ta.selectionEnd
    }
  }

  test("markers the app sets for the new text are not shifted again") {
    val text    = Rx.variable("a\nb\nerr")
    val markers = Rx.variable(Seq.empty[LineMarker])
    // Subscribed before the editor mounts, as a linter would be
    val lint = text.run { t =>
      markers :=
        t.split("\n", -1)
          .zipWithIndex
          .collect {
            case (l, i) if l == "err" =>
              LineMarker(i + 1, "error")
          }
          .toSeq
    }
    val m = mount(CodeEditor(text).withMarkers(markers))
    settle().map { _ =>
      def markerRow: Int =
        val rows = m.container.querySelectorAll(".uni-code-gutter-row")
        (0 until rows.length).indexWhere(i =>
          rows(i).asInstanceOf[dom.Element].querySelector(".uni-code-marker") != null
        )
      markerRow shouldBe 2
      text := "x\na\nb\nerr"
      markerRow shouldBe 3
      lint.cancel
    }
  }

  test("F8 moves to the next marker, describes it, and Alt-Enter activates it") {
    var clicked = Seq.empty[Int]
    val text    = Rx.variable("a\nb\nc\nd")
    val markers = Rx.variable(
      Seq(LineMarker(2, "info", "two", clickable = true), LineMarker(4, "error", "four"))
    )
    val m = mount(CodeEditor(text).withMarkers(markers).onMarkerClick(i => clicked :+= i))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(0, 0)
      def described: String =
        dom.document.getElementById(ta.getAttribute("aria-describedby")).textContent
      fireEvent.keyDown(ta, "F8") shouldBe false
      ta.selectionStart shouldBe 2
      described shouldBe "two"
      dom.document.body.querySelector(":scope > .uni-code-hover").textContent shouldBe "two"
      fireEvent.keyDown(ta, "Enter", altKey = true) shouldBe false
      clicked shouldBe Seq(0)
      fireEvent.keyDown(ta, "F8")
      ta.selectionStart shouldBe 6
      described shouldBe "four"
      // The error marker isn't clickable, so Alt-Enter goes on to the browser
      fireEvent.keyDown(ta, "Enter", altKey = true) shouldBe true
      fireEvent.keyDown(ta, "F8", shiftKey = true)
      ta.selectionStart shouldBe 2
    }
  }

end CodeEditorTest
