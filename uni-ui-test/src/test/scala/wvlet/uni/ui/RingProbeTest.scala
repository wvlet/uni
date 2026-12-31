package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.playwright.Playwright

import scala.language.implicitConversions

/** Probe only: does the last real input decide the focus ring of a dialog opened by code? */
class RingProbeTest extends DomTestSupport:
  private def ring(label: String, input: Rx[Unit]): Rx[Boolean] =
    mount(button(id -> "ring-probe", "Click"))
    Playwright
      .click("#ring-probe")
      .flatMap(_ => input)
      .flatMap { _ =>
        dom.document.activeElement.asInstanceOf[dom.HTMLElement].blur()
        mount(AlertDialog(Rx.variable(true), title = "Delete?").withConfirmLabel("Delete"))
        settle()
      }
      .map { _ =>
        val a = dom.document.activeElement
        val r = a.matches(":focus-visible")
        println(s"RING PROBE ${label}: focused=${a.textContent} ring=${r}")
        r
      }

  test("after a click there is no ring") {
    ring("click", Rx.single(())).map(_ shouldBe false)
  }

  test("after a click and a key there is a ring") {
    ring("click+F2", Playwright.press("F2")).map(_ shouldBe true)
  }
