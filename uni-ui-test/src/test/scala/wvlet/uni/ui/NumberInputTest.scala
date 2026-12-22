package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.empty
import wvlet.uni.test.playwright.Playwright
import wvlet.uni.ui.agent.*
import wvlet.uni.ui.base.NumberText

import scala.language.implicitConversions

class NumberInputTest extends DomTestSupport:

  private def field(m: Mounted): dom.html.Input = m.get("input").asInstanceOf[dom.html.Input]

  private def attr(el: dom.Element, name: String): Option[String] = Option(el.getAttribute(name))

  private def leave(m: Mounted): Unit = field(m).dispatchEvent(dom.Event("blur"))

  test("numbers are read as each language writes them") {
    val en = NumberText.of("en")
    val de = NumberText.of("de")
    val fr = NumberText.of("fr")
    en.parse("1,500") shouldBe Some(1500.0)
    en.parse("1,234,567.5") shouldBe Some(1234567.5)
    en.parse("12,34,567") shouldBe Some(1234567.0)
    en.parse("1,5") shouldBe Some(1.5)
    de.parse("1,5") shouldBe Some(1.5)
    de.parse("1.500") shouldBe Some(1500.0)
    de.parse("1.5") shouldBe Some(1.5)
    de.parse("1.234,5") shouldBe Some(1234.5)
    de.parse("0.125") shouldBe Some(0.125)
    en.parse("0,500") shouldBe Some(0.5)
    fr.parse("1\u202f234,5") shouldBe Some(1234.5)
    en.parse("１２．５") shouldBe Some(12.5)
    en.parse("٤٢") shouldBe Some(42.0)
    en.parse("−3") shouldBe Some(-3.0)
    en.parse(" .5 ") shouldBe Some(0.5)
    Seq("", "abc", "1,23.5", "1.2.3", "-+1", "1e5", "5 apples", "-", ".").foreach { s =>
      en.parse(s) shouldBe None
    }
  }

  test("numbers are written without noise") {
    val en = NumberText.of("en")
    en.format(1234567.0, None) shouldBe "1234567"
    en.format(0.1, None) shouldBe "0.1"
    en.format(0.0000001, None) shouldBe "0.0000001"
    en.format(3.14159, Some(2)) shouldBe "3.14"
    en.format(-0.001, Some(2)) shouldBe "0.00"
    en.format(1.005, Some(2)) shouldBe "1.01"
    NumberText.round(1.005, 2) shouldBe 1.01
    NumberText.round(-1.005, 2) shouldBe -1.01
    (1 / NumberText.round(-0.001, 2) > 0) shouldBe true
    NumberText.of("de").format(1.5, None) shouldBe "1,5"
    NumberText.add(0.1, 0.2) shouldBe 0.3
    NumberText.times(0.7, 10) shouldBe 7.0
  }

  test("typed text is taken over on Enter or on leaving, and moves into the range") {
    val n    = Rx.variable(5.0)
    var seen = Seq.empty[Any]
    val m    = mount(NumberInput(n).withRange(1, 20).onChange(d => seen :+= d.value))
    fireEvent.input(field(m), "15")
    n.get shouldBe 5.0
    fireEvent.keyDown(field(m), "Enter")
    n.get shouldBe 15.0
    fireEvent.input(field(m), "99")
    leave(m)
    n.get shouldBe 20.0
    field(m).value shouldBe "20"
    seen shouldBe Seq(15.0, 20.0)
  }

  test("text that isn't a number, and an emptied field, go back to the last number") {
    val n = Rx.variable(5.0)
    val m = mount(NumberInput(n))
    Seq("abc", "").foreach { s =>
      fireEvent.input(field(m), s)
      leave(m)
      n.get shouldBe 5.0
      field(m).value shouldBe "5"
    }
  }

  test("leaving an unedited field keeps a number it can't show or that is out of range") {
    val n = Rx.variable(3.14159)
    val m = mount(NumberInput(n).withDecimals(2).withRange(0, 3))
    field(m).value shouldBe "3.14"
    field(m).focus()
    leave(m)
    n.get shouldBe 3.14159
  }

  test("an optional number is empty for None") {
    val n = Rx.variable(Option(2.0))
    val m = mount(NumberInput.optional(n))
    fireEvent.input(field(m), " ")
    leave(m)
    n.get shouldBe None
    attr(field(m), "aria-valuenow") shouldBe None
    fireEvent.keyDown(field(m), "ArrowUp")
    n.get shouldBe Some(1.0)
  }

  test("keys step the number exactly and stop at the limits") {
    val n                    = Rx.variable(0.1)
    val m                    = mount(NumberInput(n).withStep(0.1).withRange(0, 2))
    def key(k: String): Unit = fireEvent.keyDown(field(m), k)
    key("ArrowUp")
    key("ArrowUp")
    n.get shouldBe 0.3
    key("PageUp")
    n.get shouldBe 1.3
    key("End")
    n.get shouldBe 2.0
    key("ArrowUp")
    n.get shouldBe 2.0
    key("Home")
    n.get shouldBe 0.0
    fireEvent.input(field(m), "1.55")
    key("ArrowDown")
    n.get shouldBe 1.45
    field(m).value shouldBe "1.45"
  }

  test("Home and End are left to the browser without limits") {
    val n = Rx.variable(5.0)
    val m = mount(NumberInput(n))
    val e = dom.KeyboardEvent(
      "keydown",
      new dom.KeyboardEventInit:
        key = "Home";
        cancelable = true
    )
    field(m).dispatchEvent(e)
    e.defaultPrevented shouldBe false
    n.get shouldBe 5.0
  }

  test("a held button repeats, stops at the limit, and is one undo entry") {
    val n       = Rx.variable(1.0)
    val m       = mount(NumberInput(n).withRange(0, 4)(id -> "number-hold"))
    val history = UiHistory.record()
    val more    = m.get("[data-slot=number-input-increase]").asInstanceOf[dom.html.Button]
    fireEvent.pointerDown(more)
    n.get shouldBe 2.0
    Rx.delay(900, java.util.concurrent.TimeUnit.MILLISECONDS)
      .map { _ =>
        try
          n.get shouldBe 4.0
          more.disabled shouldBe true
          history.entries.size shouldBe 1
          history.undo(history.entries.head)
          n.get shouldBe 1.0
        finally
          history.close()
      }
  }

  test("a held arrow key is one undo entry, and a new press is another") {
    val n                 = Rx.variable(1.0)
    val m                 = mount(NumberInput(n))
    val history           = UiHistory.record()
    def up(held: Boolean) = field(m).dispatchEvent(
      dom.KeyboardEvent(
        "keydown",
        new dom.KeyboardEventInit:
          key = "ArrowUp"
          repeat = held
      )
    )
    try
      Seq(false, true, true, false).foreach(up)
      n.get shouldBe 5.0
      history.entries.size shouldBe 2
    finally
      history.close()
  }

  test("a mouse click steps once, and so does a press without a pointer") {
    val n = Rx.variable(1.0)
    val m = mount(NumberInput(n)(id -> "number-click"))
    Playwright
      .click("#number-click [data-slot=number-input-increase]")
      .map { _ =>
        n.get shouldBe 2.0
        m.get("[data-slot=number-input-decrease]").asInstanceOf[dom.html.Button].click()
        n.get shouldBe 1.0
      }
  }

  test("a refused change puts the old number back") {
    val n = Rx.variable(5.0)
    val m = mount(NumberInput(n).onChange(_.cancel()))
    fireEvent.input(field(m), "7")
    fireEvent.keyDown(field(m), "Enter")
    n.get shouldBe 5.0
    field(m).value shouldBe "5"
    fireEvent.keyDown(field(m), "ArrowUp")
    field(m).value shouldBe "5"
  }

  test("phones get the number keyboard only when it can type every allowed number") {
    def mode(n: NumberInput) = attr(field(mount(n)), "inputmode")
    mode(NumberInput(Rx.variable(1.0))) shouldBe Some("text")
    mode(NumberInput(Rx.variable(1.0)).withMin(0)) shouldBe Some("decimal")
    mode(NumberInput(Rx.variable(1.0)).withMin(0).withDecimals(0)) shouldBe Some("numeric")
  }

  test("a field names the number, and it follows the spin button pattern") {
    val n = Rx.variable(5.0)
    val m = mount(Field("Memory", NumberInput(n).withRange(1, 20).withUnit("GB")))
    m.get("label").getAttribute("for") shouldBe field(m).id
    attr(field(m), "aria-valuetext") shouldBe Some("5 GB")
    checkPattern(field(m), AriaPattern.SpinButton).map(_ shouldBe empty)
  }

  test("an agent's number is rounded before it is checked against the range") {
    val n = Rx.variable(1.0)
    mount(NumberInput(n).withRange(0, 2.5).withDecimals(0).withLabel("Count"))
    val agent = UiAgent.install()
    agent
      .act("numberinput:count", "setValue", Some("2.5"))
      .map { r =>
        agent.uninstall()
        r.status shouldBe ActStatus.Refused
        n.get shouldBe 1.0
      }
  }

  test("an agent sets a number in the range, and clears an optional one") {
    val n = Rx.variable(Option(5.0))
    mount(Field("Memory", NumberInput.optional(n).withRange(1, 20)))
    val agent = UiAgent.install()
    val ref   = "numberinput:memory"
    agent
      .act(ref, "setValue", Some("99"))
      .flatMap { r =>
        r.status shouldBe ActStatus.Refused
        agent.act(ref, "setValue", Some("7.5"))
      }
      .flatMap { r =>
        r.status shouldBe ActStatus.Applied
        n.get shouldBe Some(7.5)
        agent.act(ref, "clear")
      }
      .map { _ =>
        n.get shouldBe None
        agent.uninstall()
      }
  }

end NumberInputTest
