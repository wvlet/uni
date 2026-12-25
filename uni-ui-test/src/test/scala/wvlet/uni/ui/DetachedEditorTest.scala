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
import wvlet.uni.text.syntax.{CompletionItem, CompletionKind, HoverInfo, Language, LanguageSupport}

import scala.collection.mutable.ArrayBuffer
import scala.language.implicitConversions
import scala.scalajs.js

/** CodeEditor and DataTable cells in a detached window, and back in the page. */
class DetachedEditorTest extends DetachedWindowSupport:

  private val mac = dom.window.navigator.platform.toUpperCase.contains("MAC")

  private def editorOf(w: dom.Window): dom.html.TextArea = find(w, ".uni-code-input").asInstanceOf[
    dom.html.TextArea
  ]

  // Untrusted key events insert nothing, so insert printable keys the way the browser would
  private def typeText(w: dom.Window, s: String): Unit = s.foreach { c =>
    if keyDown(w, w.document.activeElement, c.toString) then
      w.document.execCommand("insertText", false, c.toString): Unit
  }

  private def mod(w: dom.Window, key: String, shift: Boolean = false): Boolean = keyDown(
    w,
    w.document.activeElement,
    key,
    ctrlKey = !mac,
    metaKey = mac,
    shiftKey = shift
  )

  // The Edit and context menus send beforeinput; false when the editor's history took it
  private def menu(w: dom.Window, command: String): Boolean = editorOf(w).dispatchEvent(
    event(
      w,
      "InputEvent",
      "beforeinput",
      js.Dynamic.literal(inputType = command, bubbles = true, cancelable = true)
    )
  )

  private def shown(w: dom.Window, selector: String): Boolean = exists(
    w,
    s"${selector}[data-state=visible]"
  )

  // The same steps in the detached window, and in the page after the panel came back
  private def both(editor: RxElement)(steps: dom.Window => Rx[Unit]): Rx[Unit] =
    detachedAndBack(editor)(w => settle().flatMap(_ => steps(w))) {
      steps(dom.window)
    }

  test("typing, helper edits, undo, and redo work in a detached window") {
    val text = Rx.variable("")
    both(CodeEditor(text).withLanguage(Language.sql)) { w =>
      val ta = editorOf(w)
      text := ""
      settle().map { _ =>
        ta.focus()
        typeText(w, "a (b")
        text.get shouldBe "a (b)"
        mod(w, "z") shouldBe false
        text.get shouldBe "a ()"
        mod(w, "z") shouldBe false
        text.get shouldBe "a "
        w.document.queryCommandEnabled("redo") shouldBe true
        mod(w, "z", shift = true) shouldBe false
        text.get shouldBe "a ()"
        menu(w, "historyUndo") shouldBe false
        text.get shouldBe "a "
        menu(w, "historyRedo") shouldBe false
        text.get shouldBe "a ()"
        // Through the browser's editing command, which keeps its Undo menu item enabled
        var inputType = ""
        ta.addEventListener(
          "input",
          (e: dom.Event) => inputType = s"${e.asInstanceOf[js.Dynamic].inputType}"
        )
        keyDown(w, ta, "Tab")
        inputType shouldBe "insertText"
      }
    }
  }

  test("undo and redo steps move with the panel to its window and back") {
    val text = Rx.variable("")
    val ed   = CodeEditor(text).withLanguage(Language.sql)
    detachedAndBack(ed) { w =>
      settle().map { _ =>
        editorOf(w).focus()
        typeText(w, "one two three")
        mod(w, "z") shouldBe false
        text.get shouldBe "one two "
        editorOf(w).setSelectionRange(1, 3)
      }
    } {
      val w  = dom.window
      val ta = editorOf(w)
      (ta.selectionStart, ta.selectionEnd) shouldBe (1, 3)
      ta.focus()
      mod(w, "z", shift = true) shouldBe false
      text.get shouldBe "one two three"
      mod(w, "z") shouldBe false
      mod(w, "z") shouldBe false
      text.get shouldBe "one "
      // Typing after the move is a step of its own
      ta.setSelectionRange(4, 4)
      typeText(w, "x")
      mod(w, "z") shouldBe false
      text.get shouldBe "one "
      mod(w, "z") shouldBe false
      text.get shouldBe ""
      settle()
    }
  }

  test("closed blocks, the selection, and the scroll position move with the panel") {
    val source = (1 to 100).map(i => s"f${i} {\n  a\n  b\n}").mkString("\n")
    val text   = Rx.variable(source)
    val ed     = CodeEditor(text).withLanguage(Language.javascript).withReadOnly(true).withFolding()
    def badges(w: dom.Window): Int = w.document.querySelectorAll(".uni-code-fold-badge").length
    var top                        = ""
    detachedAndBack(div(style := "height: 200px;", ed)) { w =>
      settle().map { _ =>
        val ta = editorOf(w)
        ta.value shouldBe source
        val arrow = find(w, ".uni-code-fold-slot[data-fold=open]")
        arrow.dispatchEvent(event(w, "MouseEvent", "click", js.Dynamic.literal(bubbles = true)))
        ta.value shouldBe source.replaceFirst("  a\n  b\n", "")
        badges(w) shouldBe 1
        ed.foldAll()
        ta.focus()
        ta.setSelectionRange(0, ta.value.length)
        ed.selectedText shouldBe source
        ta.setSelectionRange(0, 7)
        top = ta.value
      }
    } {
      val w = dom.window
      editorOf(w).value shouldBe top
      (badges(w) > 0) shouldBe true
      ed.selectedText shouldBe source.substring(0, 15)
      text.get shouldBe source
      ed.unfoldAll()
      editorOf(w).value shouldBe source
      settle()
    }
  }

  test("edits made in the page can be undone in the detached window") {
    val text  = Rx.variable("")
    val shown = Rx.variable(true)
    val ed    = CodeEditor(text).withLanguage(Language.sql)
    val m     = mount(
      div(
        shown.map(s =>
          if s then
            ed
          else
            span("closed")
        )
      )
    )
    settle()
      .flatMap { _ =>
        m.get(".uni-code-input").asInstanceOf[dom.html.TextArea].focus()
        typeText(dom.window, "one two")
        shown := false
        settle()
      }
      .flatMap { _ =>
        detached(ed) { w =>
          settle().map { _ =>
            val ta = editorOf(w)
            (ta.selectionStart, ta.selectionEnd) shouldBe (7, 7)
            ta.focus()
            mod(w, "z") shouldBe false
            text.get shouldBe "one "
          }
        }
      }
  }

  test("the history starts over when the text changed while the editor was away") {
    val text  = Rx.variable("")
    val shown = Rx.variable(true)
    val ed    = CodeEditor(text).withLanguage(Language.sql)
    val m     = mount(
      div(
        shown.map(s =>
          if s then
            ed
          else
            span("closed")
        )
      )
    )
    settle()
      .flatMap { _ =>
        editorOf(dom.window).focus()
        typeText(dom.window, "one two")
        shown := false
        settle()
      }
      .flatMap { _ =>
        text  := "one tw0"
        shown := true
        settle()
      }
      .map { _ =>
        editorOf(dom.window).focus()
        mod(dom.window, "z") shouldBe false
        text.get shouldBe "one tw0"
        mod(dom.window, "z", shift = true) shouldBe false
        text.get shouldBe "one tw0"
      }
  }

  Seq(false, true).foreach { wrapped =>
    test(s"the scroll position moves to the window and back (word wrap: ${wrapped})") {
      val text = Rx.variable(
        (1 to 3000).map(i => s"select ${i}, ${"name " * (i % 40)}").mkString("\r\n")
      )
      val editor = CodeEditor(text).withLanguage(Language.sql)
      val ed     =
        if wrapped then
          editor.withWordWrap()
        else
          editor
      val box   = div(cls -> "dw-box", styleAttr -> "flex: none; height: 200px; width: 300px", ed)
      val shown = Rx.variable(true)
      val page  = dom.window
      var line  = ""
      def scroll(w: dom.Window, share: Int) =
        val ta = editorOf(w)
        ta.dispatchEvent(event(w, "WheelEvent", "wheel", js.Dynamic.literal(bubbles = true)))
        ta.scrollTop = ta.scrollHeight / share
        ta.scrollLeft = 20
        ta.dispatchEvent(event(w, "Event", "scroll", js.Dynamic.literal()))
        line = firstLine(w)
        line.startsWith("select ") shouldBe true
      mount(
        div(
          shown.map(s =>
            if s then
              box
            else
              span("closed")
          )
        )
      )
      settle()
        .flatMap { _ =>
          eventually("the page's editor")(firstLine(page).nonEmpty)
        }
        .flatMap { _ =>
          editorOf(page).setSelectionRange(2, 5)
          scroll(page, 2)
          shown := false
          settle()
        }
        .flatMap { _ =>
          detachedAndBack(box) { w =>
            eventually("the page's lines in the window")(firstLine(w) == line)
              .flatMap { _ =>
                editorOf(w).selectionStart shouldBe 2
                editorOf(w).selectionEnd shouldBe 5
                // As when the window's stylesheet loads after the editor is there
                find(w, ".uni-code-editor").style.setProperty("--uni-code-font-size", "19px")
                eventually("the new font")(firstLine(w) != line).flatMap(_ =>
                  eventually("the same line in the new font")(firstLine(w) == line)
                )
              }
              .map(_ => scroll(w, 3))
          } {
            eventually("the window's lines in the page")(firstLine(page) == line).map { _ =>
              if !wrapped then
                editorOf(page).scrollLeft shouldBe 20.0
            }
          }
        }
    }
  }

  test("a restored scroll position stays only until the user scrolls") {
    val text = Rx.variable((1 to 3000).map(i => s"select ${i}").mkString("\n"))
    val box  = div(
      cls       -> "dw-box",
      styleAttr -> "flex: none; height: 200px; width: 300px",
      CodeEditor(text)
    )
    detachedAndBack(box) { w =>
      eventually("the editor")(firstLine(w).nonEmpty)
        .map(_ => editorOf(w).scrollTop = 9000)
        .flatMap(_ => eventually("the scroll")(!firstLine(w).endsWith("select 1")))
    } {
      val w  = dom.window
      val ta = editorOf(w)
      eventually("the restored scroll")(ta.scrollTop == 9000.0)
        .flatMap { _ =>
          ta.dispatchEvent(event(w, "WheelEvent", "wheel", js.Dynamic.literal(bubbles = true)))
          ta.scrollTop = 0
          find(w, ".dw-box").style.height = "300px"
          // The editor's resize observer runs in the first frame
          var framed = false
          w.requestAnimationFrame(_ => w.requestAnimationFrame(_ => framed = true))
          eventually("two frames")(framed)
        }
        .map { _ =>
          ta.scrollTop shouldBe 0.0
        }
    }
  }

  // The text of the line at the top of the view
  private def firstLine(w: dom.Window): String =
    val view  = editorOf(w).getBoundingClientRect().top
    val lines = w.document.querySelectorAll(".uni-code-line")
    (0 until lines.length)
      .map(lines(_).asInstanceOf[dom.HTMLElement])
      .find(_.getBoundingClientRect().bottom > view + 4)
      .map(_.textContent)
      .getOrElse("")

  test("the caret line and brackets follow the selection in a detached window") {
    val text = Rx.variable("f(a)\nb")
    both(CodeEditor(text).withLanguage(Language.sql)) { w =>
      val ta = editorOf(w)
      ta.focus()
      ta.setSelectionRange(1, 1)
      eventually("the brackets")(shown(w, ".uni-code-bracket-match"))
        .flatMap { _ =>
          shown(w, ".uni-code-current-line") shouldBe true
          val top = find(w, ".uni-code-current-line").offsetTop
          ta.setSelectionRange(6, 6)
          eventually("the second line")(find(w, ".uni-code-current-line").offsetTop > top)
        }
        .flatMap { _ =>
          shown(w, ".uni-code-bracket-match") shouldBe false
          ta.setSelectionRange(0, 2)
          eventually("the selection")(!shown(w, ".uni-code-current-line"))
        }
    }
  }

  private object Support extends LanguageSupport:
    override def complete(text: String, offset: Int) = Rx.const(
      Seq(
        CompletionItem("customers", CompletionKind.Struct),
        CompletionItem("cast", CompletionKind.Keyword)
      )
    )

    override def hover(text: String, offset: Int) = Rx.const(
      Some(HoverInfo("**docs**").withRange(0, 6))
    )

  test("completion opens in a detached window, stays in its view, and follows its scroll") {
    val text = Rx.variable("")
    both(
      div(
        styleAttr -> "height: 1500px",
        div(cls -> "dw-space"),
        CodeEditor(text).withLanguage(Language.sql.withSupport(Support)).withAutoHeight(60, 60)
      )
    ) { w =>
      val ta     = editorOf(w)
      val list   = ".uni-code-completion"
      def isOpen = find(w, list).getAttribute("data-state") == "open"
      text := ""
      ta.focus()
      typeText(w, "c")
      eventually("the list")(isOpen).flatMap { _ =>
        exists(w, s"body > ${list}") shouldBe true
        val before = find(w, list).getBoundingClientRect().top
        // As when something above the editor grows, then the page scrolls
        find(w, ".dw-space").setAttribute("style", "height: 20px")
        w.dispatchEvent(event(w, "Event", "scroll", js.Dynamic.literal()))
        (find(w, list).getBoundingClientRect().top - before) shouldBe 20.0
        find(w, ".dw-space").setAttribute("style", "height: 40px")
        w.dispatchEvent(event(w, "Event", "resize", js.Dynamic.literal()))
        (find(w, list).getBoundingClientRect().top - before) shouldBe 40.0
        find(w, ".dw-space").removeAttribute("style")
        find(w, ".uni-code-completion-label").click()
        text.get shouldBe "customers"
        isOpen shouldBe false
        settle()
      }
    }
  }

  test("completion and hover cards fit the detached window, not the page") {
    val text = Rx.variable("select 1")
    detached(
      div(
        // The window's bottom edge, which is well inside the page
        styleAttr -> "position: fixed; bottom: 0; left: 0; width: 300px; height: 60px",
        CodeEditor(text).withLanguage(Language.sql.withSupport(Support))
      )
    ) { w =>
      settle().flatMap { _ =>
        val ta = editorOf(w)
        ta.focus()
        ta.setSelectionRange(7, 7)
        keyDown(w, ta, " ", ctrlKey = true)
        val list = find(w, ".uni-code-completion")
        list.getAttribute("data-state") shouldBe "open"
        (list.getBoundingClientRect().bottom <= w.innerHeight) shouldBe true
        keyDown(w, ta, "Escape")
        val r = find(w, ".uni-code-keyword").getBoundingClientRect()
        ta.dispatchEvent(
          event(
            w,
            "MouseEvent",
            "mousemove",
            js.Dynamic.literal(clientX = r.left + 3, clientY = r.top + r.height / 2, bubbles = true)
          )
        )
        def card = find(w, ".uni-code-hover-card")
        eventually("the hover card")(card.getAttribute("data-state") == "open").map { _ =>
          card.textContent shouldContain "docs"
          (card.getBoundingClientRect().bottom <= w.innerHeight) shouldBe true
          keyDown(w, ta, "Escape")
          card.hasAttribute("data-state") shouldBe false
        }
      }
    }
  }

  test("find and replace work in a detached window") {
    val text = Rx.variable("")
    both(CodeEditor(text).withLanguage(Language.sql)) { w =>
      val ta = editorOf(w)
      text := "one two one"
      settle()
        .flatMap { _ =>
          ta.focus()
          ta.setSelectionRange(0, 0)
          mod(w, "f") shouldBe false
          w.document.activeElement.getAttribute("aria-label") shouldBe "Find"
          typeText(w, "one")
          find(w, ".uni-code-find-count").textContent shouldBe "1 of 2"
          w.document.querySelectorAll(".uni-code-find-match[data-state]").length shouldBe 2
          // Undo in the field stays there
          menu(w, "historyUndo") shouldBe false
          text.get shouldBe "one two one"
          keyDown(w, w.document.activeElement, "Enter")
          find(w, ".uni-code-find-count").textContent shouldBe "2 of 2"
          keyDown(w, ta, "f", altKey = true, ctrlKey = !mac, metaKey = mac)
          w.document.activeElement.getAttribute("aria-label") shouldBe "Replace"
          typeText(w, "x")
          keyDown(w, w.document.activeElement, "Enter")
          text.get shouldBe "one two x"
          // The replace field keeps the focus
          w.document.activeElement.getAttribute("aria-label") shouldBe "Replace"
          ta.focus()
          ta.setSelectionRange(0, 5)
          eventually("the selection to search")(
            !find(w, "[aria-label='Find in selection']").hasAttribute("disabled")
          )
        }
        .map { _ =>
          mod(w, "z") shouldBe false
          text.get shouldBe "one two one"
          keyDown(w, find(w, ".uni-code-find-input"), "Escape")
          (w.document.activeElement eq ta) shouldBe true
        }
    }
  }

  private def label(w: dom.Window, name: String): dom.HTMLElement = find(
    w,
    s"[aria-label='${name}']"
  )

  private def value(w: dom.Window, name: String): String =
    label(w, name).asInstanceOf[dom.html.Input].value

  private def pressed(w: dom.Window): Seq[String] = Seq(
    "Match case",
    "Match whole word",
    "Use regular expression",
    "Find in selection"
  ).filter(label(w, _).getAttribute("aria-pressed") == "true")

  private def findCount(w: dom.Window): String = find(w, ".uni-code-find-count").textContent

  private def barOpen(w: dom.Window): Boolean = exists(w, ".uni-code-find[data-state=open]")

  // Shows `ed` in the page, runs `steps`, and takes it away again
  private def pageFirst(ed: RxElement)(steps: => Rx[Unit]): Rx[Unit] =
    val shown = Rx.variable(true)
    mount(
      div(
        shown.map(s =>
          if s then
            ed
          else
            span("closed")
        )
      )
    )
    settle()
      .flatMap(_ => steps)
      .flatMap { _ =>
        shown := false
        settle()
      }

  test("an open find bar moves from the page to a window and back") {
    val text = Rx.variable("One one\none two\nOne one\nend")
    val ed   = CodeEditor(text).withLanguage(Language.sql)
    val page = dom.window

    def check(w: dom.Window): Unit =
      barOpen(w) shouldBe true
      find(w, ".uni-code-find").getAttribute("data-replace") shouldBe "true"
      value(w, "Find") shouldBe "O(ne)"
      value(w, "Replace") shouldBe "$1"
      pressed(w) shouldBe Seq("Match case", "Use regular expression", "Find in selection")
      // Only the last two lines are searched
      findCount(w) shouldBe "1 of 1"
      w.document.querySelectorAll(".uni-code-find-match[data-state]").length shouldBe 1
      exists(w, ".uni-code-find-scope[data-state=visible]") shouldBe true
      find(w, ".uni-code-editor").getAttribute("data-find") shouldBe "open"
      (editorOf(w).selectionStart, editorOf(w).selectionEnd) shouldBe (16, 19)
      // The remount takes no focus
      exists(w, ".uni-code-editor:focus-within") shouldBe false

    pageFirst(ed) {
      val ta = editorOf(page)
      ta.focus()
      ta.setSelectionRange(8, 23)
      keyDown(page, ta, "f", altKey = true, ctrlKey = !mac, metaKey = mac)
      typeText(page, "$1")
      label(page, "Find").focus()
      typeText(page, "O(ne)")
      Seq("Match case", "Use regular expression", "Find in selection").foreach(
        label(page, _).click()
      )
      findCount(page) shouldBe "1 of 1"
      settle()
    }.flatMap { _ =>
      detachedAndBack(ed)(w => settle().map(_ => check(w))) {
        check(page)
        // The bar still works: Replace, then Esc
        label(page, "Replace (Enter)").click()
        text.get shouldBe "One one\none two\nne one\nend"
        keyDown(page, label(page, "Find"), "Escape")
        barOpen(page) shouldBe false
        (page.document.activeElement eq editorOf(page)) shouldBe true
        settle()
      }
    }
  }

  test("a find bar searches the whole new text when the text changed while away") {
    val text = Rx.variable("one\none\none")
    val ed   = CodeEditor(text)
    val page = dom.window
    pageFirst(ed) {
      val ta = editorOf(page)
      ta.focus()
      ta.setSelectionRange(0, 7)
      mod(page, "f")
      typeText(page, "one")
      label(page, "Find in selection").click()
      findCount(page) shouldBe "1 of 2"
      settle()
    }.flatMap { _ =>
      text := "one"
      detached(ed) { w =>
        settle().map { _ =>
          barOpen(w) shouldBe true
          value(w, "Find") shouldBe "one"
          pressed(w) shouldBe Nil
          label(w, "Find in selection").hasAttribute("disabled") shouldBe true
          findCount(w) shouldBe "1 of 1"
        }
      }
    }
  }

  test("a closed find bar stays closed after a move and keeps its text") {
    val ed = CodeEditor(Rx.variable("one two"))
    detachedAndBack(ed) { w =>
      settle().map { _ =>
        editorOf(w).focus()
        editorOf(w).setSelectionRange(0, 0)
        mod(w, "f")
        typeText(w, "two")
        label(w, "Match case").click()
        keyDown(w, label(w, "Find"), "Escape")
        editorOf(w).setSelectionRange(0, 0)
      }
    } {
      val w = dom.window
      barOpen(w) shouldBe false
      find(w, ".uni-code-editor").hasAttribute("data-find") shouldBe false
      w.document.querySelectorAll(".uni-code-find-match[data-state]").length shouldBe 0
      editorOf(w).focus()
      mod(w, "f")
      value(w, "Find") shouldBe "two"
      pressed(w) shouldBe Seq("Match case")
      settle()
    }
  }

  test("the browser's Undo and Redo items work from the first focus after a move") {
    val text   = Rx.variable("")
    var writes = Seq.empty[String]
    val ed     = CodeEditor(text).withLanguage(Language.sql)
    val page   = dom.window

    def enabled(w: dom.Window, command: String): Boolean = w.document.queryCommandEnabled(command)

    pageFirst(ed) {
      editorOf(page).focus()
      typeText(page, "one two three")
      mod(page, "z") shouldBe false
      editorOf(page).setSelectionRange(1, 3)
      settle()
    }.flatMap { _ =>
      detached(ed) { w =>
        settle().map { _ =>
          val ta  = editorOf(w)
          val run = text.run(t => writes :+= t)
          enabled(w, "undo") shouldBe false
          enabled(w, "redo") shouldBe false
          ta.focus()
          enabled(w, "undo") shouldBe true
          enabled(w, "redo") shouldBe true
          ta.value shouldBe "one two "
          (ta.selectionStart, ta.selectionEnd) shouldBe (1, 3)
          // From another field, these steps are nothing to undo or redo
          val other = w.document.createElement("input").asInstanceOf[dom.html.Input]
          w.document.body.appendChild(other)
          other.focus()
          menu(w, "historyUndo") shouldBe false
          menu(w, "historyRedo") shouldBe false
          text.get shouldBe "one two "
          ta.focus()
          menu(w, "historyRedo") shouldBe false
          text.get shouldBe "one two three"
          menu(w, "historyUndo") shouldBe false
          menu(w, "historyUndo") shouldBe false
          text.get shouldBe "one "
          // The app saw only the editor's own steps
          writes shouldBe Seq("one two ", "one two three", "one two ", "one ")
          run.cancel
        }
      }
    }
  }

  test("the first focus after a move keeps the undo steps of another field") {
    val text = Rx.variable("")
    val ed   = CodeEditor(text)
    detachedAndBack(ed) { w =>
      settle().map { _ =>
        editorOf(w).focus()
        typeText(w, "one")
      }
    } {
      val w     = dom.window
      val other = w.document.createElement("input").asInstanceOf[dom.html.Input]
      w.document.body.appendChild(other)
      other.focus()
      w.document.execCommand("insertText", false, "x")
      editorOf(w).focus()
      w.document.execCommand("undo")
      other.value shouldBe ""
      text.get shouldBe "one"
      w.document.body.removeChild(other)
      settle()
    }
  }

  test("a long text draws the lines near the view in a detached window") {
    val text = Rx.variable((1 to 3000).map(i => s"select ${i}").mkString("\n"))
    both(
      div(
        cls       -> "dw-box",
        styleAttr -> "flex: none; height: 200px; width: 300px",
        CodeEditor(text).withLanguage(Language.sql)
      )
    ) { w =>
      val ta             = editorOf(w)
      def lines          = w.document.querySelectorAll(".uni-code-line").length
      def overlay        = find(w, ".uni-code-overlay")
      def aligned        = math.abs(overlay.offsetHeight - ta.scrollHeight) <= 1
      def drawn: Boolean = overlay.textContent.contains("select 3000")
      eventually("the first lines")(lines > 0 && lines < 200 && aligned)
        .flatMap { _ =>
          drawn shouldBe false
          ta.scrollTop = ta.scrollHeight
          eventually("the last lines")(drawn)
        }
        .flatMap { _ =>
          ta.scrollTop = 0
          eventually("the first lines again")(!drawn)
        }
        .flatMap { _ =>
          val before = lines
          find(w, ".dw-box").style.height = "1500px"
          eventually("more lines for the taller view")(lines > before)
        }
        .map { _ =>
          find(w, ".dw-box").style.height = "200px"
          ta.scrollTop = 0
        }
    }
  }

  test("auto height and word wrap follow the detached window's layout") {
    val text = Rx.variable("word " * 30)
    both(
      div(
        cls       -> "dw-box",
        styleAttr -> "width: 300px",
        CodeEditor(text).withWordWrap().withAutoHeight(20, 400)
      )
    ) { w =>
      def height = find(w, ".uni-code-editor").offsetHeight
      find(w, ".dw-box").style.width = "300px"
      eventually("the height")(height > 40).flatMap { _ =>
        val before = height
        find(w, ".dw-box").style.width = "150px"
        eventually("the wrapped height")(height > before)
      }
    }
  }

  test("a closed window keeps no listeners of the editor") {
    // Counted from before the editor mounts, so patch the window as it opens
    val page                            = dom.window.asInstanceOf[js.Dynamic]
    val open                            = page.open
    val added                           = ArrayBuffer.empty[(js.Any, String, js.Any)]
    var total                           = 0
    def patch(target: js.Dynamic): Unit =
      val add    = target.addEventListener
      val remove = target.removeEventListener
      target.addEventListener =
        (
            (e: String, f: js.Any, o: js.Any) =>
              added += ((f, e, o))
              total += 1
              add.call(target, e, f, o)
        ): js.Function3[String, js.Any, js.Any, Any]
      target.removeEventListener =
        (
            (e: String, f: js.Any, o: js.Any) =>
              added -= ((f, e, o))
              remove.call(target, e, f, o)
        ): js.Function3[String, js.Any, js.Any, Any]
    page.open =
      (
          (url: String, name: String, features: String) =>
            val w = open.call(page, url, name, features)
            patch(w)
            patch(w.document)
            w
      ): js.Function3[String, String, String, js.Dynamic]
    detachedAndBack(CodeEditor(Rx.variable("a"))) { w =>
      settle().map { _ =>
        editorOf(w).focus()
        added.map(_._2).toSet.contains("selectionchange") shouldBe true
      }
    } {
      Rx.single(())
    }.map { _ =>
        (total > 0) shouldBe true
        added.map(_._2).toList shouldBe Nil
      }
      .tapOn(_ => page.open = open)
  }

  test("Enter and F2 move into a DataTable cell widget in a detached window") {
    val table = DataTable(
      Rx.const(Seq(1, 2, 3)),
      key = identity,
      columns = Seq(
        Column[Int]("n", "N", cell = n => span(n.toString)),
        Column[Int]("act", "Actions", cell = n => button(s"Open ${n}"))
      )
    )
    both(table) { w =>
      val el     = find(w, ".uni-table")
      def active = w.document.activeElement
      el.focus()
      keyDown(w, el, "Home")
      keyDown(w, el, "ArrowRight")
      keyDown(w, el, "F2")
      active.textContent shouldBe "Open 1"
      keyDown(w, active, "Escape")
      (active eq el) shouldBe true
      keyDown(w, el, "ArrowDown")
      keyDown(w, el, "Enter")
      active.textContent shouldBe "Open 2"
      keyDown(w, active, "F2")
      keyDown(w, el, "ArrowUp")
      settle()
    }
  }

end DetachedEditorTest
