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
import wvlet.uni.ui.agent.{ActStatus, UiAgent}
import wvlet.uni.ui.base.InputHistory

import java.util.concurrent.TimeUnit
import scala.language.implicitConversions
import scala.scalajs.js

/**
  * Components in a Dock panel detached into a window of its own. That window is a separate JS
  * realm, so the events here are built from its own constructors, as a user's keys and pointer
  * would be.
  */
class DetachedWindowTest extends DomTestSupport:

  private val stylesheet = dom.document.createElement("style")
  stylesheet.textContent = UniUiCss.text

  override protected def beforeAll: Unit = dom.document.head.appendChild(stylesheet)
  override protected def afterAll: Unit  = dom.document.head.removeChild(stylesheet)

  // Detaches a panel holding `content` and returns its window
  private def detached(content: RxElement)(body: dom.Window => Rx[Unit]): Rx[Unit] =
    val layout = Rx.variable(DockLayout.of("a", "p"))
    val d      = Dock(
      layout,
      label = "Dock",
      panels = Seq(DockPanel("a", title = "A", content = div("a")), DockPanel("p", "P", content))
    ).withDetach(true)
    mount(div(styleAttr -> "width: 600px; height: 400px; display: flex", d))
    d.detach("p") shouldBe true
    val w = d.windowOf("p").get
    body(w).map(_ => d.reattach("p"))

  private def event(w: dom.Window, kind: String, tpe: String, init: js.Object): dom.Event =
    val ctor = w.asInstanceOf[js.Dynamic].selectDynamic(kind)
    js.Dynamic.newInstance(ctor)(tpe, init).asInstanceOf[dom.Event]

  private def keyDown(
      w: dom.Window,
      target: dom.EventTarget,
      key: String,
      altKey: Boolean = false
  ): Boolean =
    val e = event(
      w,
      "KeyboardEvent",
      "keydown",
      js.Dynamic.literal(key = key, altKey = altKey, bubbles = true, cancelable = true)
    )
    target.dispatchEvent(e)

  private def find(w: dom.Window, selector: String): dom.HTMLElement = w
    .document
    .querySelector(selector)
    .asInstanceOf[dom.HTMLElement]

  test("events from a detached window come from another realm") {
    detached(div("x")) { w =>
      val e = event(w, "KeyboardEvent", "keydown", js.Dynamic.literal(key = "a"))
      e.isInstanceOf[dom.KeyboardEvent] shouldBe false
      ChangeSource.of(e) shouldBe ChangeSource.Keyboard
      settle()
    }
  }

  test("input history recalls entries in a detached window") {
    val draft   = Rx.variable("")
    val history = InputHistory(initial = Seq("first", "second"))
    detached(textarea(cls -> "h", value.bind(draft), history.keys(draft))) { w =>
      val field = find(w, "textarea.h")
      keyDown(w, field, "ArrowUp")
      draft.get shouldBe "second"
      keyDown(w, field, "ArrowUp")
      draft.get shouldBe "first"
      settle()
    }
  }

  test("Alt+Arrow keys reorder a list in a detached window and announce there") {
    val items: RxVar[Seq[Int]] = Rx.variable(1 to 5)
    detached(
      div(
        styleAttr -> "height: 200px; overflow: hidden",
        VirtualList(items, rowHeight = 20, key = identity, render = i => span(s"Item ${i}"))
          .withReorder(items)(styleAttr += "height: 200px")
      )
    ) { w =>
      val list = find(w, ".uni-virtual-list")
      settle().map { _ =>
        list.focus()
        keyDown(w, list, "End")
        keyDown(w, list, "Home", altKey = true)
        items.get.take(3) shouldBe Seq(5, 1, 2)
        keyDown(w, list, "ArrowDown", altKey = true)
        items.get.take(3) shouldBe Seq(1, 5, 2)
        w.document.querySelector("[data-slot=announcer]").textContent shouldContain "Moved"
      }
    }
  }

  test("a menu opens, moves focus, and closes inside a detached window") {
    val open   = Rx.variable(false)
    var chosen = List.empty[String]
    detached(
      Menu(
        open,
        trigger = Button("Edit"),
        entries = Seq(
          MenuItem("Copy").onSelect(() => chosen ::= "copy"),
          MenuItem("Paste").onSelect(() => chosen ::= "paste")
        )
      )
    ) { w =>
      val trigger = find(w, "button")
      trigger.focus()
      keyDown(w, trigger, "ArrowDown")
      open.get shouldBe true
      settle().flatMap { _ =>
        // In the window the trigger is in, not the page
        Option(dom.document.querySelector(".uni-menu")) shouldBe None
        Option(find(w, ".uni-menu")).isDefined shouldBe true
        def active = w.document.activeElement
        active.textContent shouldContain "Copy"
        keyDown(w, active, "ArrowDown")
        active.textContent shouldContain "Paste"
        // Escape closes it and gives focus back to the trigger
        keyDown(w, active, "Escape")
        open.get shouldBe false
        (active eq trigger) shouldBe true
        keyDown(w, trigger, "ArrowDown")
        settle().map { _ =>
          keyDown(w, w.document.activeElement, "Enter")
          chosen shouldBe List("copy")
        }
      }
    }
  }

  test("a tooltip shows and hides inside a detached window") {
    detached(Tooltip("Theme", trigger = Button("T")).withDelay(0)) { w =>
      val trigger = find(w, "button")
      trigger.dispatchEvent(event(w, "PointerEvent", "pointerenter", js.Dynamic.literal()))
      settle().map { _ =>
        Option(dom.document.querySelector(".uni-tooltip")) shouldBe None
        val tip = find(w, ".uni-tooltip")
        tip.textContent shouldBe "Theme"
        trigger.getAttribute("aria-describedby") shouldBe tip.id
        keyDown(w, trigger, "Escape") shouldBe false
        // Closing: the window has uni-ui.css, so the tooltip plays its exit before it goes
        trigger.hasAttribute("aria-describedby") shouldBe false
        tip.getAttribute("data-state") shouldBe "closed"
      }
    }
  }

  private def exists(w: dom.Window, selector: String): Boolean = Option(find(w, selector)).isDefined

  // Waits for an observer of the popup, and fails rather than waiting forever
  private def eventually(what: String, attempts: Int = 100)(cond: => Boolean): Rx[Unit] =
    if cond then
      Rx.single(())
    else if attempts == 0 then
      Rx.exception(AssertionError(s"${what} was not reported"))
    else
      Rx.delay(20, TimeUnit.MILLISECONDS).flatMap(_ => eventually(what, attempts - 1)(cond))

  test("portals render in the detached window") {
    detached(
      div(Portal.to("dw-root")(span(cls -> "dw-to")), Portal.toBody(span(cls -> "dw-body")))
    ) { w =>
      exists(w, "#dw-root .dw-to") shouldBe true
      exists(w, "body > div > .dw-body") shouldBe true
      exists(dom.window, ".dw-to, .dw-body") shouldBe false
      settle()
    }
  }

  test("elements in a detached window keep the page's classes") {
    detached(input(cls -> "dw-field")) { w =>
      find(w, ".dw-field").asInstanceOf[Any] shouldMatch { case _: dom.HTMLInputElement =>
      }
      settle()
    }
  }

  test("a dialog of a detached panel opens in its window and blocks only that window") {
    val open = Rx.variable(false)
    detached(
      div(
        button(cls -> "dw-open", onclick -> (() => open := true), "Open"),
        Dialog(open, content = div("Sure?")).withTitle("Remove")
      )
    ) { w =>
      val opener = find(w, ".dw-open")
      opener.focus()
      opener.click()
      settle().map { _ =>
        exists(w, "[role=dialog]") shouldBe true
        exists(dom.window, "[role=dialog]") shouldBe false
        find(w, ".uni-dock__window").hasAttribute("inert") shouldBe true
        exists(dom.window, "body > [inert]") shouldBe false
        find(w, "[role=dialog]").contains(w.document.activeElement) shouldBe true
        keyDown(w, w.document.activeElement, "Escape")
        open.get shouldBe false
        (w.document.activeElement eq opener) shouldBe true
        find(w, ".uni-dock__window").hasAttribute("inert") shouldBe false
      }
    }
  }

  test("an agent reaches a dialog open in a detached window") {
    val open  = Rx.variable(true)
    val agent = UiAgent.install()
    detached(Dialog(open, content = div("Sure?")).withTitle("Remove")) { _ =>
      settle()
        .flatMap { _ =>
          val ref = agent.query(kind = Some("dialog")).map(_.ref)
          ref.size shouldBe 1
          agent.act(ref.head, "close")
        }
        .map { r =>
          r.status shouldBe ActStatus.Applied
          open.get shouldBe false
          agent.uninstall()
        }
    }
  }

  test("a press in the page leaves a detached window's dialog open and closes its popover") {
    val dialog  = Rx.variable(true)
    val popover = Rx.variable(true)
    detached(Dialog(dialog, content = div("Sure?")).withTitle("Remove")) { w =>
      mount(Popover(popover, trigger = Button("More"), content = div("Details")))
      def press(win: dom.Window, target: dom.Element): Unit = target.dispatchEvent(
        event(win, "PointerEvent", "pointerdown", js.Dynamic.literal(bubbles = true))
      )
      settle().map { _ =>
        press(dom.window, dom.document.body)
        dialog.get shouldBe true
        popover.get shouldBe false
        // Its own backdrop still dismisses it
        press(w, w.document.body)
        dialog.get shouldBe false
      }
    }
  }

  test("a command palette in a detached window scrolls to the highlighted row") {
    val open = Rx.variable(true)
    detached(
      CommandPalette(open, Rx.const((1 to 60).map(i => Command(s"c${i}", s"Command ${i}"))))
    ) { w =>
      settle().map { _ =>
        val field = find(w, "input")
        (1 to 40).foreach(_ => keyDown(w, field, "ArrowDown"))
        val row = find(w, ".uni-palette__item[data-active=true]")
        row.textContent shouldContain "Command 41"
        val list = find(w, "[role=listbox]")
        (list.scrollTop > 0) shouldBe true
        (row.getBoundingClientRect().bottom <= list.getBoundingClientRect().bottom + 1) shouldBe
          true
        open := false
      }
    }
  }

  test("ClickOutside sees presses in the detached window") {
    val shown = Rx.variable(true)
    detached(
      div(div(cls -> "dw-panel", ClickOutside.hide(shown), span("in")), div(cls -> "dw-out", "out"))
    ) { w =>
      def press(selector: String): Unit = find(w, selector).dispatchEvent(
        event(w, "MouseEvent", "mousedown", js.Dynamic.literal(bubbles = true))
      )
      settle().map { _ =>
        press(".dw-panel span")
        shown.get shouldBe true
        press(".dw-out")
        shown.get shouldBe false
      }
    }
  }

  test("resize and intersection bindings follow the detached window") {
    val size    = Rx.variable((0.0, 0.0))
    val visible = Rx.variable(false)
    detached(
      div(
        cls       -> "dw-box",
        styleAttr -> "width: 120px; height: 30px",
        Resize.observe(size),
        Intersection.observe(visible)
      )
    ) { w =>
      eventually("the first size")(size.get._1 == 120.0)
        .flatMap { _ =>
          find(w, ".dw-box").style.width = "90px"
          eventually("the new size")(size.get == (90.0, 30.0))
        }
        .flatMap(_ => eventually("the intersection")(visible.get))
    }
  }

  test("global shortcuts and pressed keys work in a detached window until it closes") {
    var saves = 0
    val bound = Keyboard.bind("ctrl+s", () => saves += 1)
    var held  = Option.empty[(dom.Window, dom.EventTarget)]
    def ctrlS(w: dom.Window, target: dom.EventTarget): Unit = target.dispatchEvent(
      event(
        w,
        "KeyboardEvent",
        "keydown",
        js.Dynamic.literal(key = "s", ctrlKey = true, bubbles = true, cancelable = true)
      )
    )
    detached(input(cls -> "dw-field")) { w =>
      val field = find(w, ".dw-field")
      ctrlS(w, field)
      saves shouldBe 1
      Keyboard.isPressedNow("s") shouldBe true
      Keyboard.currentModifiers.ctrl shouldBe true
      held = Some((w, w))
      settle()
    }.map { _ =>
      // The window closed with the keys down, and its listeners are gone
      Keyboard.isPressedNow("s") shouldBe false
      Keyboard.currentModifiers.ctrl shouldBe false
      held.foreach(ctrlS(_, _))
      saves shouldBe 1
      ctrlS(dom.window, dom.document.body)
      saves shouldBe 2
      bound.cancel
    }
  }

  test("Focus follows the focused element into a detached window and back") {
    detached(div(input(cls -> "dw-field"), input(id -> "dw-second"))) { w =>
      Focus.currentActive
      find(w, ".dw-field").focus()
      Focus.currentActive.exists(_ eq find(w, ".dw-field")) shouldBe true
      val restore = Focus.saveAndRestore()
      Focus.focusById("dw-second")
      Focus.currentActive.map(_.id) shouldBe Some("dw-second")
      restore()
      Focus.currentActive.exists(_ eq find(w, ".dw-field")) shouldBe true
      settle()
    }.map { _ =>
      Focus.currentActive.forall(_.ownerDocument eq dom.document) shouldBe true
    }
  }

  test("stylesheets added, changed, and removed later reach a detached window") {
    def sheet(css: String): dom.Element =
      val e = dom.document.createElement("style")
      e.textContent = css
      e
    detached(div(cls -> "dw-styled", "x")) { w =>
      def color: String = w.getComputedStyle(find(w, ".dw-styled")).color
      val first         = sheet(".dw-styled { color: rgb(1, 0, 0) }")
      val second        = sheet(".dw-styled { color: rgb(2, 0, 0) }")
      val loaded        = find(w, "head style")
      dom.document.head.appendChild(second)
      settle()
        .flatMap { _ =>
          color shouldBe "rgb(2, 0, 0)"
          // Placed before the other, so that one still wins
          dom.document.head.insertBefore(first, second)
          settle()
        }
        .flatMap { _ =>
          color shouldBe "rgb(2, 0, 0)"
          // Moved to the end, so it wins; the one it passed keeps its element
          val passed = w.document.head.querySelectorAll("style").last
          dom.document.head.appendChild(first)
          settle().map { _ =>
            color shouldBe "rgb(1, 0, 0)"
            w.document.head.contains(passed) shouldBe true
            (passed.nextElementSibling.textContent == first.textContent) shouldBe true
            dom.document.head.insertBefore(first, second)
          }
        }
        .flatMap(_ => settle())
        .flatMap { _ =>
          color shouldBe "rgb(2, 0, 0)"
          second.setAttribute("media", "print")
          settle()
        }
        .flatMap { _ =>
          color shouldBe "rgb(1, 0, 0)"
          // As Vite's hot reload does
          first.textContent = ".dw-styled { color: rgb(3, 0, 0) }"
          settle()
        }
        .flatMap { _ =>
          color shouldBe "rgb(3, 0, 0)"
          first.remove()
          second.remove()
          settle()
        }
        .map { _ =>
          (color == "rgb(3, 0, 0)") shouldBe false
          // The sheets that didn't change stayed in place, so they weren't loaded again
          (find(w, "head style") eq loaded) shouldBe true
        }
    }
  }

end DetachedWindowTest
