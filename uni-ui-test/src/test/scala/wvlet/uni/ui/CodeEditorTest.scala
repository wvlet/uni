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
import wvlet.uni.text.syntax.{CompletionItem, CompletionKind, HoverInfo, Language, LanguageSupport}

import java.util.concurrent.TimeUnit

import scala.language.implicitConversions
import scala.scalajs.js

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
      meta: Boolean = false,
      alt: Boolean = false
  ): Unit =
    // Untrusted key events insert nothing, so insert printable keys the way the browser would
    if fireEvent.keyDown(
        ta,
        key,
        code,
        ctrlKey = ctrl,
        shiftKey = shift,
        altKey = alt,
        metaKey = meta
      ) && key.length == 1 && !ctrl && !meta && !alt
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
      typeKey(ta, "z", ctrl = !mac, meta = mac)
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

  test("Mod-/ toggles one block comment around the lines in CSS") {
    val text = Rx.variable("a {\n  color: red;\n  top: 0;\n}")
    val m    = mount(CodeEditor(text).withLanguage(Language.css))
    settle().map { _ =>
      val ta                       = editorOf(m)
      val original                 = text.get
      def selection: String        = ta.value.substring(ta.selectionStart, ta.selectionEnd)
      def commentKey(): Unit       = typeKey(ta, "/", ctrl = true, meta = true)
      def caretAt(s: String): Unit =
        val i = text.get.indexOf(s)
        ta.setSelectionRange(i, i)
      ta.focus()

      // A caret stays with its text
      caretAt("red")
      commentKey()
      text.get shouldBe "a {\n  /* color: red; */\n  top: 0;\n}"
      ta.value.substring(ta.selectionStart).startsWith("red") shouldBe true
      ta.selectionStart shouldBe ta.selectionEnd
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe original
      ta.selectionStart shouldBe original.indexOf("red")
      typeKey(ta, "z", shift = true, ctrl = !mac, meta = mac)
      commentKey()
      text.get shouldBe original
      ta.selectionStart shouldBe original.indexOf("red")

      // Several lines take one comment, and stay selected
      ta.setSelectionRange(original.indexOf("red"), original.indexOf("top") + 1)
      commentKey()
      text.get shouldBe "a {\n  /* color: red;\n  top: 0; */\n}"
      selection shouldBe "  /* color: red;\n  top: 0; */"
      // From any of its lines, Mod-/ removes the whole comment
      caretAt("top")
      commentKey()
      text.get shouldBe original
      ta.selectionStart shouldBe original.indexOf("top")
    }
  }

  test("Mod-/ leaves lines that mix code with block comments, and blank lines") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.css))
    settle().map { _ =>
      val ta                         = editorOf(m)
      def toggled(s: String): String =
        text := s
        ta.setSelectionRange(0, s.length)
        typeKey(ta, "/", ctrl = true, meta = true)
        text.get
      ta.focus()
      toggled("a {} /* b */") shouldBe "a {} /* b */"
      toggled("/* a */ b {}") shouldBe "/* a */ b {}"
      toggled("  \n") shouldBe "  \n"
      // Lines of only comments all come back in, whatever their spacing
      toggled("/* a {} */\n  /*b {}*/") shouldBe "a {}\n  b {}"
      toggled("/**/") shouldBe ""
      toggled("/* */") shouldBe ""
      // A comment mark in a string above the lines is not the start of their comment
      text := "a::before { content: '/*' }\n/* b {} */"
      ta.setSelectionRange(text.get.length, text.get.length)
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "a::before { content: '/*' }\nb {}"
      // An unclosed comment loses its opening mark
      toggled("/* a {}\nb {}") shouldBe "a {}\nb {}"
      // A comment mark in a string is not an enclosing comment
      toggled("a::before { content: '<!--' }") shouldBe "/* a::before { content: '<!--' } */"
    }
  }

  test("Mod-/ in HTML uses the comments of the script or style around the line") {
    val html = "<p>a</p>\n<style>\n  a { top: 0 }\n</style>\n<script>\n  run()\n</script>\n<p>b</p>"
    val text = Rx.variable(html)
    val m    = mount(CodeEditor(text).withLanguage(Language.html))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      def toggleAt(s: String): Unit =
        val i = text.get.indexOf(s)
        ta.setSelectionRange(i, i)
        typeKey(ta, "/", ctrl = true, meta = true)
      val places = Seq("a</p>", "top", "run", "b</p>")
      places.foreach(toggleAt)
      text.get shouldBe
        "<!-- <p>a</p> -->\n<style>\n  /* a { top: 0 } */\n</style>\n<script>\n  // run()\n</script>\n<!-- <p>b</p> -->"
      places.foreach(toggleAt)
      text.get shouldBe html
      // The closing tag ends the style or script even in a comment
      Seq("</style>", "</script>").foreach(toggleAt)
      text.get shouldBe html
    }
  }

  test("Mod-/ comments XML elements out") {
    val text = Rx.variable("<a>\n  <b/>\n</a>")
    val m    = mount(CodeEditor(text).withLanguage(Language.xml))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(6, 6)
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "<a>\n  <!-- <b/> -->\n</a>"
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "<a>\n  <b/>\n</a>"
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

  test("Alt-Up/Down move lines and Shift-Alt-Up/Down copy them, one undo step each") {
    val text = Rx.variable("a\nb\nc")
    val m    = mount(CodeEditor(text))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(2, 2)
      typeKey(ta, "ArrowDown", alt = true)
      text.get shouldBe "a\nc\nb"
      ta.selectionStart shouldBe 4
      typeKey(ta, "ArrowUp", alt = true)
      typeKey(ta, "ArrowUp", alt = true)
      text.get shouldBe "b\na\nc"
      ta.selectionStart shouldBe 0
      // At the first line, Alt-Up changes nothing
      typeKey(ta, "ArrowUp", alt = true)
      text.get shouldBe "b\na\nc"
      // Two selected lines copy below as a block, which stays selected
      ta.setSelectionRange(2, 5)
      typeKey(ta, "ArrowDown", alt = true, shift = true)
      text.get shouldBe "b\na\nc\na\nc"
      ta.value.substring(ta.selectionStart, ta.selectionEnd) shouldBe "a\nc"
      ta.selectionStart shouldBe 6
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "b\na\nc"
    }
  }

  test("undo and redo of a helper edit put the selection back") {
    val text = Rx.variable("ab\ncd\nef")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      // A caret in the middle of line 1 moves down with its line
      ta.setSelectionRange(1, 1)
      typeKey(ta, "ArrowDown", alt = true)
      text.get shouldBe "cd\nab\nef"
      (ta.selectionStart, ta.selectionEnd) shouldBe (4, 4)
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "ab\ncd\nef"
      (ta.selectionStart, ta.selectionEnd) shouldBe (1, 1)
      typeKey(ta, "z", shift = true, ctrl = !mac, meta = mac)
      text.get shouldBe "cd\nab\nef"
      (ta.selectionStart, ta.selectionEnd) shouldBe (4, 4)
      // A selection that Mod-/ comments out comes back as it was
      ta.setSelectionRange(3, 8)
      typeKey(ta, "/", ctrl = true, meta = true)
      text.get shouldBe "cd\n-- ab\n-- ef"
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "cd\nab\nef"
      (ta.selectionStart, ta.selectionEnd) shouldBe (3, 8)
      // Two helper edits undo in order, each to its own caret
      ta.setSelectionRange(0, 0)
      typeKey(ta, "ArrowDown", alt = true)
      typeKey(ta, "ArrowDown", alt = true)
      text.get shouldBe "ab\nef\ncd"
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      (ta.selectionStart, ta.selectionEnd) shouldBe (3, 3)
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      (ta.selectionStart, ta.selectionEnd) shouldBe (0, 0)
      text.get shouldBe "cd\nab\nef"
    }
  }

  test("undo takes typing back a word at a time, and an app write starts a new history") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql))
    settle()
      .map { _ =>
        val ta = editorOf(m)
        ta.focus()
        def undo(): Unit = typeKey(ta, "z", ctrl = !mac, meta = mac)
        def redo(): Unit = typeKey(ta, "z", shift = true, ctrl = !mac, meta = mac)
        "select 1 from".foreach(c => typeKey(ta, c.toString))
        undo()
        text.get shouldBe "select 1 "
        undo()
        text.get shouldBe "select "
        redo()
        text.get shouldBe "select 1 "
        (ta.selectionStart, ta.selectionEnd) shouldBe (9, 9)
        // Backspaces in a row are one step
        dom.document.execCommand("delete")
        dom.document.execCommand("delete")
        text.get shouldBe "select "
        undo()
        text.get shouldBe "select 1 "
        // Typing over a selection is one step, and a space after a helper edit joins the next word
        ta.setSelectionRange(7, 8)
        "42".foreach(c => typeKey(ta, c.toString))
        text.get shouldBe "select 42 "
        undo()
        text.get shouldBe "select 1 "
        ta.setSelectionRange(9, 9)
        typeKey(ta, "(")
        typeKey(ta, ")")
        " x".foreach(c => typeKey(ta, c.toString))
        text.get shouldBe "select 1 () x"
        undo()
        text.get shouldBe "select 1 ()"
        // The Edit and context menus undo through the same history
        val menuUndo = dom.InputEvent(
          "beforeinput",
          js.Dynamic
            .literal(inputType = "historyUndo", cancelable = true)
            .asInstanceOf[dom.InputEventInit]
        )
        ta.dispatchEvent(menuUndo) shouldBe false
        text.get shouldBe "select 1 "
        // Not while another field has focus: its own undo comes first
        val field = dom.document.createElement("input").asInstanceOf[dom.html.Input]
        m.container.appendChild(field)
        field.focus()
        val otherUndo = dom.InputEvent(
          "beforeinput",
          js.Dynamic
            .literal(inputType = "historyUndo", cancelable = true)
            .asInstanceOf[dom.InputEventInit]
        )
        ta.dispatchEvent(otherUndo) shouldBe true
        text.get shouldBe "select 1 "
        field.remove()
        ta.focus()
        // An app write starts a new history
        text := "from t"
      }
      .flatMap(_ => settle())
      .map { _ =>
        val ta = editorOf(m)
        typeKey(ta, "z", ctrl = !mac, meta = mac)
        text.get shouldBe "from t"
      }
  }

  test("the browser's Redo stays enabled while the editor has a step to redo") {
    val text   = Rx.variable("a")
    var writes = Seq.empty[String]
    val m      = mount(CodeEditor(text))
    settle().map { _ =>
      val ta                                 = editorOf(m)
      def enabled(command: String): Boolean  = dom.document.queryCommandEnabled(command)
      def modZ(shift: Boolean = false): Unit = typeKey(
        ta,
        "z",
        shift = shift,
        ctrl = !mac,
        meta = mac
      )
      ta.focus()
      ta.setSelectionRange(1, 1)
      " b c".foreach(c => typeKey(ta, c.toString))
      enabled("redo") shouldBe false
      val run = text.run(t => writes :+= t)
      modZ()
      text.get shouldBe "a b "
      enabled("redo") shouldBe true
      (ta.selectionStart, ta.selectionEnd) shouldBe (4, 4)
      modZ()
      text.get shouldBe "a"
      enabled("redo") shouldBe true
      // The menu item sends beforeinput, which the editor's history answers
      def menuRedo(): Unit = ta.dispatchEvent(
        new dom.InputEvent(
          "beforeinput",
          js.Dynamic
            .literal(inputType = "historyRedo", bubbles = true, cancelable = true)
            .asInstanceOf[dom.InputEventInit]
        )
      )
      menuRedo()
      text.get shouldBe "a b "
      enabled("redo") shouldBe true
      menuRedo()
      text.get shouldBe "a b c"
      enabled("redo") shouldBe false
      // The app saw only the editor's own steps
      writes shouldBe Seq("a b c", "a b ", "a", "a b ", "a b c")
      // Typing drops the steps to redo
      modZ()
      typeKey(ta, "x")
      enabled("redo") shouldBe false
      run.cancel
    }
  }

  test("a closing bracket typed on a blank line lines up with its opening line") {
    val text                      = Rx.variable("")
    val m                         = mount(CodeEditor(text).withLanguage(Language.sql))
    def ta                        = editorOf(m)
    def typeText(s: String): Unit = s.foreach(c => typeKey(ta, c.toString))
    settle()
      .flatMap { _ =>
        ta.focus()
        typeText("select f(")
        ta.setSelectionRange(9, 10)
        dom.document.execCommand("delete")
        typeKey(ta, "Enter")
        typeText("a")
        typeKey(ta, "Enter")
        typeKey(ta, "Enter")
        // Enter leaves no indent on the blank line it passes
        text.get shouldBe "select f(\n  a\n\n  "
        typeText(")")
        text.get shouldBe "select f(\n  a\n\n)"
        text := ""
        settle()
      }
      .flatMap { _ =>
        // Typing the closing bracket the editor already put on the next line steps over it
        typeText("f(")
        typeKey(ta, "Enter")
        typeText("a")
        typeKey(ta, "Enter")
        text.get shouldBe "f(\n  a\n  \n)"
        typeText(")")
        text.get shouldBe "f(\n  a\n)"
        ta.selectionStart shouldBe text.get.length
        // Text after the caret stays put
        text := "f(\n  x"
        settle()
      }
      .flatMap { _ =>
        ta.setSelectionRange(5, 5)
        typeKey(ta, ")")
        text.get shouldBe "f(\n  )x"
        // A bracket inside a string doesn't count
        text := "  x = '{'\n    "
        settle()
      }
      .map { _ =>
        ta.setSelectionRange(text.get.length, text.get.length)
        typeKey(ta, "}")
        text.get shouldBe "  x = '{'\n    }"
      }
  }

  test("a focused editor highlights the cursor line and the matching bracket") {
    val text = Rx.variable("f(a, ')')\ng[(\n  1)]")
    val m    = mount(
      div(style := "width: 300px; height: 120px;", CodeEditor(text).withLanguage(Language.sql))
    )
    def visible(sel: String): Seq[dom.HTMLElement] =
      val all = m.container.querySelectorAll(sel)
      (0 until all.length)
        .map(all(_).asInstanceOf[dom.HTMLElement])
        .filter(_.getAttribute("data-state") == "visible")
    def left(el: dom.HTMLElement): Double = el.getBoundingClientRect().left
    val ta                                = () => editorOf(m)
    settle()
      .flatMap { _ =>
        visible(".uni-code-current-line") shouldBe Seq.empty
        ta().focus()
        // After `f(`: its `)` pairs with the last one on the line, not the quoted ')'
        ta().setSelectionRange(2, 2)
        settle()
      }
      .flatMap { _ =>
        val line = visible(".uni-code-current-line")
        line.size shouldBe 1
        val firstLine = m
          .container
          .querySelectorAll(".uni-code-line")(0)
          .asInstanceOf[dom.HTMLElement]
        line.head.getBoundingClientRect().top shouldBe firstLine.getBoundingClientRect().top
        val boxes = visible(".uni-code-bracket-match")
        boxes.size shouldBe 2
        val width = boxes.head.getBoundingClientRect().width
        // `(` is the 2nd character and its `)` the 9th
        math.round((left(boxes(1)) - left(boxes(0))) / width) shouldBe 7
        // Across lines: `(` on line 2 pairs with the `)` on line 3
        ta().setSelectionRange(13, 13)
        settle()
      }
      .flatMap { _ =>
        val boxes = visible(".uni-code-bracket-match")
        boxes.size shouldBe 2
        (boxes(1).getBoundingClientRect().top > boxes(0).getBoundingClientRect().top) shouldBe true
        // A selection or blur hides the highlights
        ta().setSelectionRange(0, 3)
        settle()
      }
      .flatMap { _ =>
        visible(".uni-code-current-line") shouldBe Seq.empty
        visible(".uni-code-bracket-match") shouldBe Seq.empty
        ta().setSelectionRange(1, 1)
        ta().blur()
        settle()
      }
      .map { _ =>
        visible(".uni-code-current-line") shouldBe Seq.empty
      }
  }

  // The find keys take the platform's Mod key only
  private val mac = dom.window.navigator.platform.toUpperCase.contains("MAC")

  private def findBar(m: Mounted): dom.Element = m.get(".uni-code-find")

  private def findFields(m: Mounted): Seq[dom.html.Input] =
    val all = m.container.querySelectorAll(".uni-code-find-input")
    (0 until all.length).map(all(_).asInstanceOf[dom.html.Input])

  private def findButton(m: Mounted, label: String): dom.Element = m.get(
    s".uni-code-find-button[aria-label^='${label}']"
  )

  private def matchStates(m: Mounted): Seq[String] =
    val all = m.container.querySelectorAll(".uni-code-find-match[data-state]")
    (0 until all.length).map(all(_).asInstanceOf[dom.Element].getAttribute("data-state"))

  test("Mod-F finds matches, Enter steps through them, and Esc returns to the text") {
    val text = Rx.variable("foo bar\nFoo baz\nfoo")
    val m    = mount(div(style := "width: 400px; height: 160px;", CodeEditor(text)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "f", ctrl = !mac, meta = mac)
      findBar(m).getAttribute("data-state") shouldBe "open"
      // Without the replace row
      findBar(m).hasAttribute("data-replace") shouldBe false
      val query = findFields(m).head
      dom.document.activeElement shouldBe query
      fireEvent.input(query, "foo")
      val count = m.get(".uni-code-find-count")
      count.textContent shouldBe "1 of 3"
      (ta.selectionStart, ta.selectionEnd) shouldBe (0, 3)
      matchStates(m) shouldBe Seq("current", "visible", "visible")
      // Only the current match is outlined, so it stands out without the unpainted selection
      def outlines: Seq[String] =
        val all = m.container.querySelectorAll(".uni-code-find-match[data-state]")
        (0 until all.length).map(i =>
          dom.window.getComputedStyle(all(i).asInstanceOf[dom.HTMLElement]).outlineStyle
        )
      outlines shouldBe Seq("solid", "none", "none")
      // The first line moves below the bar
      val firstMatch = m.get(".uni-code-find-match[data-state='current']").getBoundingClientRect()
      (firstMatch.top >= findBar(m).getBoundingClientRect().bottom) shouldBe true
      fireEvent.keyDown(query, "Enter")
      count.textContent shouldBe "2 of 3"
      (ta.selectionStart, ta.selectionEnd) shouldBe (8, 11)
      matchStates(m) shouldBe Seq("visible", "current", "visible")
      fireEvent.keyDown(query, "Enter", shiftKey = true)
      fireEvent.keyDown(query, "Enter", shiftKey = true)
      count.textContent shouldBe "3 of 3"
      // Match case skips `Foo`; the search goes on from the current match
      fireEvent.click(findButton(m, "Match case"))
      findButton(m, "Match case").getAttribute("aria-pressed") shouldBe "true"
      count.textContent shouldBe "2 of 2"
      fireEvent.input(query, "nothing")
      count.textContent shouldBe "No results"
      findBar(m).getAttribute("data-results") shouldBe "none"
      fireEvent.input(query, "foo")
      (ta.selectionStart, ta.selectionEnd) shouldBe (16, 19)
      // Enter wraps around to the first match
      fireEvent.keyDown(query, "Enter")
      count.textContent shouldBe "1 of 2"
      // Edits in the text update the matches
      ta.focus()
      ta.setSelectionRange(0, 0)
      dom.document.execCommand("insertText", false, "foo ")
      matchStates(m).size shouldBe 3
      typeKey(ta, "f", ctrl = !mac, meta = mac)
      fireEvent.keyDown(findFields(m).head, "Escape")
      findBar(m).hasAttribute("data-state") shouldBe false
      matchStates(m) shouldBe Seq.empty
      dom.document.activeElement shouldBe ta
    }
  }

  test("Alt-Mod-F opens the replace row; Replace steps and Replace all is one undo step") {
    val text = Rx.variable("a.b.A.b.a")
    val m    = mount(div(style := "width: 400px; height: 160px;", CodeEditor(text)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
      findBar(m).getAttribute("data-replace") shouldBe "true"
      val Seq(query, replacement) = findFields(m)
      dom.document.activeElement shouldBe replacement
      fireEvent.input(query, "a")
      m.get(".uni-code-find-count").textContent shouldBe "1 of 3"
      replacement.value = "xy"
      // Enter replaces the selected match and selects the next one
      fireEvent.keyDown(replacement, "Enter")
      text.get shouldBe "xy.b.A.b.a"
      ta.value.substring(ta.selectionStart, ta.selectionEnd) shouldBe "A"
      dom.document.activeElement shouldBe replacement
      fireEvent.click(findButton(m, "Replace all"))
      text.get shouldBe "xy.b.xy.b.xy"
      m.get(".uni-code-find-count").textContent shouldBe "Replaced 2"
      ta.focus()
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "xy.b.A.b.a"
      // Esc on a bar button closes the bar too
      fireEvent.keyDown(findButton(m, "Replace all"), "Escape")
      findBar(m).hasAttribute("data-state") shouldBe false
      m.get(".uni-code-editor").hasAttribute("data-find") shouldBe false
    }
  }

  test("the Replace button replaces one match per click") {
    val text = Rx.variable("a a a")
    val m    = mount(div(style := "width: 400px; height: 160px;", CodeEditor(text)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
      val Seq(query, replacement) = findFields(m)
      fireEvent.input(query, "a")
      replacement.value = "b"
      val button = findButton(m, "Replace (")
      // A click focuses the button, which takes the selection out of the text area
      button.asInstanceOf[dom.HTMLElement].focus()
      fireEvent.click(button)
      button.asInstanceOf[dom.HTMLElement].focus()
      fireEvent.click(button)
      text.get shouldBe "b b a"
      m.get(".uni-code-find-count").textContent shouldBe "1 of 1"
    }
  }

  test("undo in the text skips typing in the find fields") {
    val text = Rx.variable("a b")
    val m    = mount(div(style := "width: 400px; height: 160px;", CodeEditor(text)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
      val Seq(query, replacement) = findFields(m)
      fireEvent.input(query, "a")
      replacement.value = "x"
      fireEvent.keyDown(replacement, "Enter")
      text.get shouldBe "x b"
      // Typing in a field after the replace goes on the page's one undo history
      val field = findFields(m)(1)
      field.focus()
      dom.document.execCommand("insertText", false, "y")
      field.value shouldBe "xy"
      ta.focus()
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "a b"
      findFields(m)(1).value shouldBe "xy"
    }
  }

  test("a read-only editor finds text but has no replace row") {
    val text = Rx.variable("abc abc")
    val m    = mount(div(style := "height: 100px;", CodeEditor(text).withReadOnly(true)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
      findBar(m).getAttribute("data-state") shouldBe "open"
      findBar(m).hasAttribute("data-replace") shouldBe false
      fireEvent.input(findFields(m).head, "abc")
      m.get(".uni-code-find-count").textContent shouldBe "1 of 2"
    }
  }

  test("a find pattern reads plain text, whole words, and regular expressions") {
    def find(line: String, query: String, options: FindOptions = FindOptions()): Seq[String] =
      FindPattern
        .compile(query, options)
        .toSeq
        .flatMap(_.findIn(line, 0))
        .map(m => s"${m.start}:${line.substring(m.start, m.end)}")
    find("aAaa", "aa") shouldBe Seq("0:aA", "2:aa")
    find("aAaa", "aa", FindOptions(matchCase = true)) shouldBe Seq("2:aa")
    find("a.c abc", ".") shouldBe Seq("1:.")
    find("a\\b [x]-{y}/$ ^(z)|", "[x]-{y}/$ ^(z)|") shouldBe Seq("4:[x]-{y}/$ ^(z)|")
    val word = FindOptions(wholeWord = true)
    find("id user_id id2 (id) éid ID", "id", word) shouldBe Seq("0:id", "16:id", "24:ID")
    // An edge of the query that isn't a word character needs no word edge in the text
    find("f(x) g(x)", "(x)", word) shouldBe Seq("1:(x)", "6:(x)")
    // A match may start inside a rejected one
    find("xa a a", "a a", word) shouldBe Seq("3:a a")
    val regex = FindOptions(regex = true)
    find("t1, t22, t", "t\\d+", regex) shouldBe Seq("0:t1", "4:t22")
    find("t1 at2", "t\\d", regex.copy(wholeWord = true)) shouldBe Seq("0:t1")
    // Another alternative can end at a word edge
    find("foobar", "foo|foobar", regex.copy(wholeWord = true)) shouldBe Seq("0:foobar")
    FindPattern.compile("a)(b", regex.copy(wholeWord = true)) shouldBe None
    // Empty matches don't count
    find("baac", "a*", regex) shouldBe Seq("1:aa")
    find("a😀b", ".", regex) shouldBe Seq("0:a", "1:😀", "3:b")
    // Unicode mode refuses this escape
    find("a-b", "a\\-b", regex) shouldBe Seq("0:a-b")
    FindPattern.compile("(", regex) shouldBe None

    def replaced(line: String, query: String, by: String, options: FindOptions): String =
      val p = FindPattern.compile(query, options).get
      p.replacement(line, p.findIn(line, 0).last, by)
    replaced("x a=1", "(\\w+)=(\\w+)", "$2=$1 $& $$", regex) shouldBe "1=a a=1 $"
    // The text around the match counts
    replaced("a1 b1", "(?<=b)1", "[$&]", regex) shouldBe "[1]"
    replaced("a1", "1", "$&", FindOptions()) shouldBe "$&"
  }

  test("the find bar's whole word and regular expression buttons change the matches") {
    val text = Rx.variable("id = user_id\nid2 = 10")
    val m    = mount(div(style := "width: 500px; height: 160px;", CodeEditor(text)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
      val Seq(query, replacement) = findFields(m)
      def count: String           = m.get(".uni-code-find-count").textContent
      fireEvent.input(query, "id")
      count shouldBe "1 of 3"
      fireEvent.click(findButton(m, "Match whole word"))
      findButton(m, "Match whole word").getAttribute("aria-pressed") shouldBe "true"
      count shouldBe "1 of 1"
      fireEvent.click(findButton(m, "Match whole word"))
      fireEvent.click(findButton(m, "Use regular expression"))
      fireEvent.input(query, "(\\w+) = (")
      count shouldBe "Invalid pattern"
      findBar(m).getAttribute("data-results") shouldBe "none"
      matchStates(m) shouldBe Seq.empty
      fireEvent.input(query, "(\\w+) = (\\w+)")
      count shouldBe "1 of 2"
      // Matches differ in length
      (ta.selectionStart, ta.selectionEnd) shouldBe (0, 12)
      replacement.value = "$2 = $1"
      fireEvent.click(findButton(m, "Replace all"))
      text.get shouldBe "user_id = id\n10 = id2"
      ta.focus()
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "id = user_id\nid2 = 10"
      // The selected text is found as it is
      text := "a.b axb"
      ta.setSelectionRange(0, 3)
      typeKey(ta, "f", ctrl = !mac, meta = mac)
      findFields(m).head.value shouldBe "a\\.b"
      count shouldBe "1 of 1"
    }
  }

  test("the find bar's buttons wrap in a narrow editor, and the text starts below them") {
    val text             = Rx.variable("a")
    val m                = mount(div(style := "width: 600px; height: 200px;", CodeEditor(text)))
    def box(sel: String) = m.get(sel).getBoundingClientRect()
    def fits: Boolean    =
      val close = findButton(m, "Close").getBoundingClientRect()
      close.right <= box(".uni-code-find").right && box(".uni-code-find-input").width > 100 &&
      box(".uni-code-line").top >= box(".uni-code-find").bottom
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        typeKey(ta, "f", ctrl = !mac, meta = mac)
        fits shouldBe true
        val wide = box(".uni-code-find").height
        m.container.firstElementChild.asInstanceOf[dom.HTMLElement].style.width = "260px"
        waitUntil(box(".uni-code-find").height > wide && fits)
      }
      .map(_ => fits shouldBe true)
  }

  test("a find scope keeps to its text across edits") {
    def positionAt(t: String, i: Int): LineCol =
      val head = t.substring(0, i)
      LineCol(head.count(_ == '\n'), i - head.lastIndexOf('\n') - 1)

    /** Edit a text with the scope in `[ ]`, where `|` in the new text is the caret */
    def edited(before: String, after: String): String =
      val text  = before.replace("[", "").replace("]", "")
      val scope = FindScope.of(
        positionAt(text, before.indexOf('[')),
        positionAt(text, before.indexOf(']') - 1)
      )
      val lines = CodeLines()
      lines.update(text)
      val change = lines.update(after.replace("|", "")).get
      scope
        .moved(change, lines.lines, positionAt(after, after.indexOf('|')))
        .map { s =>
          val ls = lines.lines.slice(s.start.line, s.end.line + 1).toIndexedSeq
          val t  = ls.mkString("\n")
          if s.whole then
            t
          else
            t.substring(s.start.col, t.length - ls.last.length + s.end.col)
        }
        .getOrElse("(none)")
    val line = "foo [bar] baz"
    edited(line, "foo bar baX|z") shouldBe "bar"
    edited(line, "foo bar b|") shouldBe "bar"
    edited(line, "foo bar b\n|az") shouldBe "bar"
    edited(line, "fo\n|o bar baz") shouldBe "bar"
    edited(line, "f|r baz") shouldBe "r"
    edited(line, "// foo bar baz|") shouldBe "bar"
    edited(line, "foo bXX|ar baz") shouldBe "bXXar"
    edited(line, "foo b\n|ar baz") shouldBe "b\nar"
    edited(line, "foo b| baz") shouldBe "b"
    edited(line, "foo | baz") shouldBe "(none)"
    edited(line, "|") shouldBe "(none)"
    // At its edges, also where the same character repeats
    edited(line, "foo b|bar baz") shouldBe "bar"
    edited(line, "foo barr| baz") shouldBe "bar"
    edited(line, "new\n|foo bar baz") shouldBe "bar"
    edited("x\ny\nfoo [bar] baz\nz", "|foo bar baz\nz") shouldBe "bar"
    edited("x\nfoo [bar] baz", "  x\n  foo bar baz|") shouldBe "bar"
    edited("x\n[bar]\ny", "x\n|y") shouldBe "(none)"
    // Whole lines
    val lines = "a\n[b\nc]\nd"
    edited(lines, "a1|\nb\nc\nd") shouldBe "b\nc"
    edited(lines, "a\nb\nX\n|c\nd") shouldBe "b\nX\nc"
    edited(lines, "a\n|c\nd") shouldBe "c"
    edited(lines, "a\n|d") shouldBe "(none)"
  }

  test("find in selection can't be on without a searched part") {
    val text        = Rx.variable("a\na\na")
    val m           = mount(div(style := "width: 500px; height: 200px;", CodeEditor(text)))
    def scopeButton = findButton(m, "Find in selection").asInstanceOf[dom.html.Button]
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        ta.setSelectionRange(0, 3)
        typeKey(ta, "f", ctrl = !mac, meta = mac)
        fireEvent.input(findFields(m).head, "a")
        fireEvent.click(scopeButton)
        m.get(".uni-code-find-count").textContent.endsWith("of 2") shouldBe true
        // A click in the text takes the selection away, but not the searched part
        ta.focus()
        ta.setSelectionRange(5, 5)
        settle()
      }
      .flatMap(_ => settle())
      .map { _ =>
        scopeButton.disabled shouldBe false
        fireEvent.click(scopeButton)
        scopeButton.getAttribute("aria-pressed") shouldBe "false"
        scopeButton.disabled shouldBe true
        m.get(".uni-code-find-count").textContent.endsWith("of 3") shouldBe true
      }
  }

  test("find in selection searches and replaces only the selected lines, also after edits") {
    val text            = Rx.variable("a 1\na 2\na 3\na 4")
    val m               = mount(div(style := "width: 500px; height: 200px;", CodeEditor(text)))
    def scopeButton     = findButton(m, "Find in selection").asInstanceOf[dom.html.Button]
    def count: String   = m.get(".uni-code-find-count").textContent
    def scopeBox        = m.get(".uni-code-find-scope").getBoundingClientRect()
    def lineBox(i: Int) = m
      .container
      .querySelectorAll(".uni-code-line")(i)
      .asInstanceOf[dom.HTMLElement]
      .getBoundingClientRect()
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        // From the middle of line 2 to the middle of line 3
        ta.setSelectionRange(5, 10)
        typeKey(ta, "ƒ", code = "KeyF", alt = true, ctrl = !mac, meta = mac)
        fireEvent.input(findFields(m).head, "a")
        count shouldBe "3 of 4"
        scopeButton.disabled shouldBe false
        fireEvent.click(scopeButton)
        scopeButton.getAttribute("aria-pressed") shouldBe "true"
        // Whole lines, though the find moved the selection
        count shouldBe "1 of 2"
        ta.selectionStart shouldBe 4
        (math.abs(scopeBox.top - lineBox(1).top) < 1) shouldBe true
        (math.abs(scopeBox.bottom - lineBox(2).bottom) < 1) shouldBe true
        // Edits above and inside keep the scope on its text
        ta.focus()
        ta.setSelectionRange(0, 0)
        dom.document.execCommand("insertText", false, "a\n")
        count.endsWith("of 2") shouldBe true
        ta.setSelectionRange(9, 9)
        dom.document.execCommand("insertText", false, "\na")
        text.get shouldBe "a\na 1\na 2\na\na 3\na 4"
        count.endsWith("of 3") shouldBe true
        findFields(m)(1).value = "b"
        fireEvent.click(findButton(m, "Replace all"))
        text.get shouldBe "a\na 1\nb 2\nb\nb 3\na 4"
        fireEvent.click(scopeButton)
        // The search goes on from the end of the last replacement
        count shouldBe "3 of 3"
        // Closing the bar ends it, and one word selected in the text doesn't offer it
        fireEvent.keyDown(findFields(m).head, "Escape")
        ta.setSelectionRange(0, 1)
        typeKey(ta, "f", ctrl = !mac, meta = mac)
        scopeButton.disabled shouldBe true
        // Selecting a part of a line while the bar is open does
        text := "xx axx a"
        ta.focus()
        ta.setSelectionRange(1, 5)
        waitUntil(!scopeButton.disabled)
      }
      .map { _ =>
        val ta = editorOf(m)
        fireEvent.click(scopeButton)
        fireEvent.input(findFields(m).head, "x")
        count shouldBe "1 of 2"
        // Typing before that part on its line moves it
        ta.focus()
        ta.setSelectionRange(0, 0)
        dom.document.execCommand("insertText", false, "xx")
        count.endsWith("of 2") shouldBe true
        // Without its text, the scope ends
        ta.setSelectionRange(0, ta.value.length)
        dom.document.execCommand("delete")
        scopeButton.getAttribute("aria-pressed") shouldBe "false"
        scopeButton.disabled shouldBe true
        text := "x\nx"
        count.endsWith("of 2") shouldBe true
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

  /**
    * Checks that the drawn lines and gutter rows are the document's, where the text area has them
    */
  private def checkRows(m: Mounted, text: String): Unit =
    val ta     = editorOf(m)
    val doc    = text.split("\n", -1)
    val els    = m.container.querySelectorAll(".uni-code-line")
    val gutter = m.container.querySelectorAll(".uni-code-gutter-row")
    val first  =
      dom
        .window
        .getComputedStyle(m.get(".uni-code-gutter-inner"))
        .asInstanceOf[js.Dynamic]
        .counterReset
        .toString
        .split(" ")(1)
        .toInt
    (els.length < 400) shouldBe true
    gutter.length shouldBe els.length
    val shown = (0 until els.length).map(els(_).textContent)
    shown shouldBe doc.slice(first, first + els.length).toSeq
    def rect(e: dom.Node) = e.asInstanceOf[dom.HTMLElement].getBoundingClientRect()
    // They cover the view, and gutter rows line up with their lines
    val view = ta.getBoundingClientRect()
    (first == 0 || rect(els(0)).top <= view.top) shouldBe true
    (first + els.length == doc.length || rect(els(els.length - 1)).bottom >= view.bottom) shouldBe
      true
    (0 until els.length).foreach { i =>
      (math.abs(rect(els(i)).top - rect(gutter(i)).top) < 0.6) shouldBe true
    }
    // The overlay is as tall as the text area's content
    val overlay = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
    (math.abs(math.max(overlay.offsetHeight, ta.clientHeight) - ta.scrollHeight) <= 1) shouldBe true

  end checkRows

  private def scrollTo(ta: dom.html.TextArea, top: Double): Unit =
    ta.scrollTop = top
    ta.dispatchEvent(dom.Event("scroll"))

  /** Wait for a frame or a timer to do its work, up to 5 seconds */
  private def waitUntil(cond: => Boolean, tries: Int = 250): Rx[Unit] =
    if cond then
      Rx.single(())
    else
      tries > 0 shouldBe true
      Rx.delay(20, TimeUnit.MILLISECONDS).flatMap(_ => waitUntil(cond, tries - 1))

  Seq(false, true).foreach { wrapped =>
    test(s"a long text draws only the lines near the view (word wrap: ${wrapped})") {
      val text = Rx.variable(
        (1 to 3000).map(i => s"select ${i}, ${"name " * (i % 40)}").mkString("\n")
      )
      val editor = CodeEditor(text).withLanguage(Language.sql).withLineNumbers()
      // A row height that isn't a multiple of the browser's layout unit
      val m = mount(
        div(
          style := "width: 400px; height: 200px; --uni-code-font-size: 13.37px;",
          if wrapped then
            editor.withWordWrap()
          else
            editor
        )
      )
      def edit(start: Int, end: Int, s: String): Unit =
        val ta = editorOf(m)
        ta.focus()
        ta.setSelectionRange(start, end)
        if s.isEmpty then
          dom.document.execCommand("delete")
        else
          dom.document.execCommand("insertText", false, s)
      settle()
        .flatMap { _ =>
          val ta = editorOf(m)
          checkRows(m, text.get)
          Seq(0.5, 0.501, 0.499, 1.0, 0.0, 0.3).foreach { at =>
            scrollTo(ta, ta.scrollHeight * at)
            checkRows(m, text.get)
          }
          // Edits near the view, above it, below it, and across it
          val mid = text.get.indexOf("select 1000,")
          edit(mid, mid, "a\nb\n")
          checkRows(m, text.get)
          edit(0, 0, "a\nb\nc\n")
          checkRows(m, text.get)
          edit(text.get.length, text.get.length, "\nz")
          checkRows(m, text.get)
          edit(text.get.indexOf("select 5,"), text.get.indexOf("select 1500,"), "")
          checkRows(m, text.get)
          text := text.get.patch(20, "line\n" * 500, 0)
          checkRows(m, text.get)
          // From a long text to a short one and back
          val long = text.get
          text := "select 1\nfrom t"
          checkRows(m, text.get)
          text := long
          checkRows(m, text.get)
          // A font change moves every line
          m.get(".uni-code-editor")
            .asInstanceOf[dom.HTMLElement]
            .style
            .setProperty("--uni-code-font-size", "17px")
          val overlay = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
          waitUntil(math.abs(overlay.offsetHeight - ta.scrollHeight) <= 1)
        }
        .flatMap { _ =>
          // A font of the same height with other widths wraps lines elsewhere
          val ta     = editorOf(m)
          val before = ta.scrollHeight
          m.get(".uni-code-editor")
            .asInstanceOf[dom.HTMLElement]
            .style
            .setProperty("--uni-font-mono", "serif")
          (ta.scrollHeight != before) shouldBe wrapped
          val overlay = m.get(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
          waitUntil(math.abs(overlay.offsetHeight - ta.scrollHeight) <= 1)
        }
        .map { _ =>
          val ta = editorOf(m)
          scrollTo(ta, ta.scrollHeight / 2)
          checkRows(m, text.get)
        }
    }
  }

  test("a long text keeps its colors, markers, find matches, and revealed line right") {
    val source = (1 to 5000).map(i => s"select ${i}").mkString("\n")
    val text   = Rx.variable(source)
    val editor = CodeEditor(text)
      .withLanguage(Language.sql)
      .withLineNumbers()
      .withMarkers(Rx.variable(Seq(LineMarker(4000, "error", "bad", clickable = true))))
    val m = mount(div(style := "width: 400px; height: 200px;", editor))
    def lineOf(s: String): Option[dom.Element] =
      val els = m.container.querySelectorAll(".uni-code-line")
      (0 until els.length).map(els(_).asInstanceOf[dom.Element]).find(_.textContent == s)
    def inView(e: dom.Element): Boolean =
      val r = e.getBoundingClientRect()
      val v = editorOf(m).getBoundingClientRect()
      r.top >= v.top && r.bottom <= v.bottom
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        m.container.querySelector(".uni-code-marker") shouldBe null
        fireEvent.keyDown(ta, "F8")
        editor.cursor.line shouldBe 4000
        val marker = m.get(".uni-code-marker")
        marker.getBoundingClientRect().height > 0 shouldBe true
        inView(lineOf("select 4000").get) shouldBe true
        editor.revealLine(2500)
        inView(lineOf("select 2500").get) shouldBe true
        typeKey(ta, "f", ctrl = !mac, meta = mac)
        fireEvent.input(findFields(m).head, "select 4321")
        val found = m.get(".uni-code-find-match[data-state='current']").getBoundingClientRect()
        val line  = lineOf("select 4321").get
        inView(line) shouldBe true
        (math.abs(found.top - line.getBoundingClientRect().top) < 4) shouldBe true
        fireEvent.keyDown(findFields(m).head, "Escape")
        // An opened comment colors the rest in slices
        ta.setSelectionRange(0, 0)
        dom.document.execCommand("insertText", false, "/*")
        editor.revealLine(4990)
        waitUntil(lineOf("select 4990").exists(_.innerHTML.contains("uni-code-comment")))
      }
      .map { _ =>
        val ta = editorOf(m)
        ta.setSelectionRange(2, 2)
        dom.document.execCommand("insertText", false, "*/")
        // The quote closes: the caret's line is no longer a comment, before the slices reach it
        editor.revealLine(5000)
        ta.setSelectionRange(ta.value.length, ta.value.length)
        typeKey(ta, " ")
        typeKey(ta, "'")
        text.get.endsWith("select 5000 ''") shouldBe true
        lineOf("select 5000 ''").get.innerHTML shouldContain "uni-code-keyword"
      }
  }

  test("an edit below lines that wait for their color doesn't leave them plain") {
    val text   = Rx.variable("a")
    val editor = CodeEditor(text).withLanguage(Language.sql)
    val m      = mount(div(style := "width: 400px; height: 200px;", editor))
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        text := (1 to 6000).map(i => s"select ${i}").mkString("\n")
        // The first slice ends at line 2,000, and the next one at 2,500
        editor.revealLine(2505)
        val at = ta.value.indexOf("select 2505")
        ta.setSelectionRange(at, at)
        dom.document.execCommand("insertText", false, " ")
        waitUntil(lineHtml(m).forall(_.contains("uni-code-keyword")), tries = 100)
      }
      .map(_ => lineHtml(m).size > 20 shouldBe true)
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

  // ---- Completion and hover ----

  private class TestSupport(
      items: Seq[CompletionItem] = Seq.empty,
      hoverInfo: (String, Int) => Option[HoverInfo] = (_, _) => None
  ) extends LanguageSupport:
    var requests                                     = 0
    override def triggerCharacters                   = Set('.')
    override def complete(text: String, offset: Int) =
      requests += 1
      Rx.const(items)

    override def hover(text: String, offset: Int) = Rx.const(hoverInfo(text, offset))

  private val sqlItems = Seq(
    CompletionItem("count", CompletionKind.Function, "(x)", Some("count($0)")),
    CompletionItem("customers", CompletionKind.Struct),
    CompletionItem("cast", CompletionKind.Keyword),
    CompletionItem("name", CompletionKind.Field)
  )

  private def completionList: dom.Element = dom.document.querySelector(".uni-code-completion")

  private def shownLabels: Seq[String] =
    val ls = dom.document.querySelectorAll(".uni-code-completion-label")
    (0 until ls.length).map(ls(_).textContent)

  private def listOpen: Boolean = completionList.getAttribute("data-state") == "open"

  test("Ctrl-Space opens the list, typing narrows it in the given order, and Enter inserts") {
    val text    = Rx.variable("select ")
    val support = TestSupport(sqlItems)
    val m       = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(support)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(7, 7)
      typeKey(ta, " ", ctrl = true)
      listOpen shouldBe true
      shownLabels shouldBe Seq("count", "customers", "cast", "name")
      ta.getAttribute("aria-controls") shouldBe completionList.id
      "c".foreach(c => typeKey(ta, c.toString))
      shownLabels shouldBe Seq("count", "customers", "cast")
      typeKey(ta, "ArrowDown")
      val active = dom.document.getElementById(ta.getAttribute("aria-activedescendant"))
      active.textContent shouldContain "customers"
      typeKey(ta, "u")
      shownLabels shouldBe Seq("customers")
      // One request per opening; typing filters locally
      support.requests shouldBe 1
      typeKey(ta, "Enter")
      text.get shouldBe "select customers"
      listOpen shouldBe false
    }
  }

  test("a trigger character opens the list and a snippet puts the cursor at $0") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(TestSupport(sqlItems))))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      "t.".foreach(c => typeKey(ta, c.toString))
      listOpen shouldBe true
      typeKey(ta, "Tab")
      text.get shouldBe "t.count()"
      ta.selectionStart shouldBe 8
      // The insertion is one undo step
      typeKey(ta, "z", ctrl = !mac, meta = mac)
      text.get shouldBe "t."
    }
  }

  test("Esc closes the list without arming Esc-then-Tab, and the list closes off the word") {
    val text = Rx.variable("")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(TestSupport(sqlItems))))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, " ", ctrl = true)
      listOpen shouldBe true
      typeKey(ta, "Escape")
      listOpen shouldBe false
      // Tab still indents
      fireEvent.keyDown(ta, "Tab") shouldBe false
      text.get shouldBe "  "
      // A space ends the word and closes the list
      typeKey(ta, "Escape", alt = true)
      listOpen shouldBe true
      typeKey(ta, " ")
      listOpen shouldBe false
      // No match hides the list, and Backspace brings it back
      typeKey(ta, " ", ctrl = true)
      typeKey(ta, "z")
      listOpen shouldBe false
      typeKey(ta, "Backspace")
      dom.document.execCommand("delete")
      listOpen shouldBe true
    }
  }

  test("moving the caret back to the word's start closes the list, as in Monaco") {
    val text = Rx.variable("select ")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(TestSupport(sqlItems))))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(7, 7)
      typeKey(ta, " ", ctrl = true)
      "co".foreach(c => typeKey(ta, c.toString))
      shownLabels shouldBe Seq("count")
      // ArrowLeft inside the word keeps narrowing to what is before the caret
      ta.setSelectionRange(8, 8)
      fireEvent.keyUp(ta, "ArrowLeft")
      listOpen shouldBe true
      ta.setSelectionRange(7, 7)
      fireEvent.keyUp(ta, "ArrowLeft")
      listOpen shouldBe false
      // Backspace to the word's start is an edit and keeps the list
      ta.setSelectionRange(9, 9)
      typeKey(ta, " ", ctrl = true)
      listOpen shouldBe true
      (1 to 2).foreach { _ =>
        typeKey(ta, "Backspace")
        dom.document.execCommand("delete")
      }
      fireEvent.keyUp(ta, "Backspace")
      text.get shouldBe "select "
      listOpen shouldBe true
    }
  }

  test("the list follows a scroll and closes once its word scrolls out of view") {
    val text = Rx.variable((1 to 40).map(i => s"line ${i}").mkString("\n"))
    val m    = mount(
      div(
        style := "height: 120px;",
        CodeEditor(text).withLanguage(Language.sql.withSupport(TestSupport(sqlItems)))
      )
    )
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(0, 0)
      typeKey(ta, " ", ctrl = true)
      listOpen shouldBe true
      ta.scrollTop = 400
      fireEvent.dispatch(ta, dom.Event("scroll"))
      listOpen shouldBe false
    }
  }

  test("an answer of an older request doesn't replace the list") {
    val first   = Rx.variable(Seq(CompletionItem("old")))
    val second  = Rx.variable(Seq(CompletionItem("new")))
    var calls   = 0
    val support =
      new LanguageSupport:
        override def complete(text: String, offset: Int) =
          calls += 1
          if calls == 1 then
            first
          else
            second
    val m = mount(CodeEditor(Rx.variable("")).withLanguage(Language.sql.withSupport(support)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      typeKey(ta, " ", ctrl = true)
      typeKey(ta, " ", ctrl = true)
      shownLabels shouldBe Seq("new")
      first := Seq(CompletionItem("stale"))
      shownLabels shouldBe Seq("new")
      second := Seq(CompletionItem("newer"))
      shownLabels shouldBe Seq("newer")
    }
  }

  test("a late answer after the app replaced the text closes the list") {
    val answer  = Rx.variable(Seq.empty[CompletionItem])
    val support =
      new LanguageSupport:
        override def complete(text: String, offset: Int) = answer
    val text = Rx.variable("select co")
    val m    = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(support)))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.focus()
      ta.setSelectionRange(9, 9)
      typeKey(ta, " ", ctrl = true)
      text   := ""
      answer := sqlItems
      listOpen shouldBe false
    }
  }

  test("a pause while typing a word opens the list, but not in strings, numbers, or after Esc") {
    val text    = Rx.variable("select ")
    val support = TestSupport(sqlItems)
    val m       = mount(CodeEditor(text).withLanguage(Language.sql.withSupport(support)))
    def ta      = editorOf(m)
    def pause() = Rx.delay(150, TimeUnit.MILLISECONDS)
    def typeText(s: String): Unit = s.foreach(c => typeKey(ta, c.toString))
    settle()
      .flatMap { _ =>
        ta.focus()
        ta.setSelectionRange(7, 7)
        typeText("cu")
        // Not before the pause
        listOpen shouldBe false
        pause()
      }
      .flatMap { _ =>
        listOpen shouldBe true
        shownLabels shouldBe Seq("customers")
        support.requests shouldBe 1
        // Esc closes it for the rest of this word
        typeKey(ta, "Escape")
        typeText("s")
        pause()
      }
      .flatMap { _ =>
        listOpen shouldBe false
        // A new word at the same place opens it again
        (0 until 3).foreach(_ => dom.document.execCommand("delete"))
        typeText("na")
        pause()
      }
      .flatMap { _ =>
        listOpen shouldBe true
        shownLabels shouldBe Seq("name")
        // The word as typed hides the list, so Enter starts a new line
        typeText("me")
        listOpen shouldBe false
        typeKey(ta, "Enter")
        text.get shouldBe "select name\n"
        // Back on the first line, which the small test editor shows
        dom.document.execCommand("delete")
        typeText(" na")
        pause()
      }
      .flatMap { _ =>
        listOpen shouldBe true
        typeKey(ta, "Escape")
        // Esc during the pause drops the pending open
        typeText(" na")
        typeKey(ta, "Escape")
        pause()
      }
      .flatMap { _ =>
        listOpen shouldBe false
        // Numbers and strings don't open it
        typeText(" 12 'ab")
        pause()
      }
      .map { _ =>
        listOpen shouldBe false
        support.requests shouldBe 3
      }
  }

  test("a language can turn off opening the list while typing") {
    val support =
      new LanguageSupport:
        override def suggestWhileTyping                  = false
        override def complete(text: String, offset: Int) = Rx.const(sqlItems)
    val m = mount(CodeEditor(Rx.variable("")).withLanguage(Language.sql.withSupport(support)))
    settle()
      .flatMap { _ =>
        val ta = editorOf(m)
        ta.focus()
        "cu".foreach(c => typeKey(ta, c.toString))
        Rx.delay(150, TimeUnit.MILLISECONDS)
      }
      .map { _ =>
        listOpen shouldBe false
      }
  }

  test("an editor can turn off opening the list while typing, and a click closes the list") {
    val text    = Rx.variable("select ")
    val support = TestSupport(sqlItems)
    val m       = mount(
      CodeEditor(text).withLanguage(Language.sql.withSupport(support)).noSuggestWhileTyping()
    )
    def ta = editorOf(m)
    settle()
      .flatMap { _ =>
        ta.focus()
        ta.setSelectionRange(7, 7)
        "cu".foreach(c => typeKey(ta, c.toString))
        Rx.delay(150, TimeUnit.MILLISECONDS)
      }
      .map { _ =>
        listOpen shouldBe false
        // Ctrl-Space still opens it, and a click in the text closes it
        typeKey(ta, " ", ctrl = true)
        listOpen shouldBe true
        fireEvent.mouseDown(ta)
        listOpen shouldBe false
      }
  }

  test("only an editor with language support offers completion") {
    val m = mount(CodeEditor(Rx.variable("")).withLanguage(Language.sql))
    settle().map { _ =>
      val ta = editorOf(m)
      ta.hasAttribute("aria-autocomplete") shouldBe false
      // Ctrl-Space is left to the browser
      fireEvent.keyDown(ta, " ", ctrlKey = true) shouldBe true
    }
  }

  test("hover maps the pointer to a text offset and shows Markdown at the range") {
    var asked   = -1
    val support = TestSupport(hoverInfo =
      (text, offset) =>
        asked = offset
        Some(HoverInfo("**count** rows\n\n```sql\nselect count(*)\n```").withRange(7, 12))
    )
    val text = Rx.variable("select count(x)\nfrom t")
    val m    = mount(
      div(
        style := "width: 400px; height: 200px;",
        CodeEditor(text).withLanguage(Language.sql.withSupport(support))
      )
    )
    settle().flatMap { _ =>
      val ta    = editorOf(m)
      val line  = m.container.querySelector(".uni-code-line")
      val range = dom.document.createRange()
      // The "u" of count, at offset 9
      val node = line.childNodes(2).firstChild
      range.setStart(node, 2)
      range.setEnd(node, 3)
      val r = range.getBoundingClientRect()
      fireEvent.mouseMove(ta, r.left + r.width / 2, r.top + r.height / 2)
      Rx.delay(400, TimeUnit.MILLISECONDS)
        .map { _ =>
          asked shouldBe 9
          val card = dom.document.querySelector(".uni-code-hover-card")
          card.getAttribute("data-state") shouldBe "open"
          card.innerHTML shouldContain "<strong>count</strong>"
          // A fenced block in the editor's language is colored
          card.querySelector("pre code .uni-code-keyword").textContent shouldBe "select"
          // A key closes the card
          fireEvent.keyDown(ta, "Escape")
          card.hasAttribute("data-state") shouldBe false
        }
    }
  }

end CodeEditorTest
