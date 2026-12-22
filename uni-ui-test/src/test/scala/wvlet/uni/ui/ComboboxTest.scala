package wvlet.uni.ui

import org.scalajs.dom
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.dom.testing.*
import wvlet.uni.rx.{Rx, RxVar}
import wvlet.uni.test.empty
import wvlet.uni.test.playwright.Playwright
import wvlet.uni.ui.agent.*

import java.util.concurrent.TimeUnit
import scala.language.implicitConversions

class ComboboxTest extends DomTestSupport:

  private val cities = Seq("Berlin", "Lisbon", "London", "Tokyo", "Toronto")

  private def combobox(city: RxVar[Option[String]]): Combobox[String] = Combobox(
    city,
    options = cities,
    optionLabel = s => s
  )

  private def field(m: Mounted): dom.html.Input = m.get("input").asInstanceOf[dom.html.Input]

  private def attr(el: dom.Element, name: String): Option[String] = Option(el.getAttribute(name))

  // The popup is at the end of the body; a closing one is inert
  private val openPopup = ".uni-combobox__popup:not([inert])"

  private def all(selector: String): Seq[dom.Element] =
    val xs = dom.document.querySelectorAll(selector)
    (0 until xs.length).map(xs(_))

  private def options: Seq[String] = all(s"${openPopup} [role=option]").map(_.textContent)
  private def active: Seq[String]  = all(s"${openPopup} [data-active=true]").map(_.textContent)
  private def status: String       = all(s"${openPopup} [role=status]").map(_.textContent).mkString

  private def key(m: Mounted, k: String): Unit = fireEvent.keyDown(field(m), k)

  private def pause(ms: Long): Rx[Long] = Rx.delay(ms, TimeUnit.MILLISECONDS)

  test("typing lists the matches, and Enter chooses the first") {
    val city = Rx.variable(Option.empty[String])
    val m    = mount(combobox(city))
    options shouldBe empty
    fireEvent.input(field(m), "lon")
    options.head shouldBe "London"
    active shouldBe Seq("London")
    all(s"${openPopup} mark").head.textContent shouldBe "Lon"
    key(m, "Enter")
    city.get shouldBe Some("London")
    field(m).value shouldBe "London"
    attr(field(m), "aria-expanded") shouldBe Some("false")
  }

  test("reopening lists every option, with the chosen one highlighted") {
    val m = mount(combobox(Rx.variable(Some("Tokyo"))))
    field(m).value shouldBe "Tokyo"
    key(m, "ArrowDown")
    options shouldBe cities
    active shouldBe Seq("Tokyo")
    key(m, "ArrowDown")
    active shouldBe Seq("Toronto")
    key(m, "ArrowUp")
    active shouldBe Seq("Tokyo")
  }

  test("Escape and leaving put the label back, and an emptied field clears the choice") {
    val city = Rx.variable(Option("Tokyo"))
    val m    = mount(div(combobox(city), Button("Next")))
    field(m).focus()
    fireEvent.input(field(m), "Lon")
    Playwright
      .press("Escape")
      .map { _ =>
        field(m).value shouldBe "Tokyo"
        fireEvent.input(field(m), "Lon")
        m.get("button").asInstanceOf[dom.html.Button].focus()
        field(m).value shouldBe "Tokyo"
        city.get shouldBe Some("Tokyo")
        field(m).focus()
        fireEvent.input(field(m), "")
        city.get shouldBe Some("Tokyo")
        m.get("button").asInstanceOf[dom.html.Button].focus()
        city.get shouldBe None
        field(m).value shouldBe ""
      }
  }

  test("a press outside also clears an emptied field") {
    val city = Rx.variable(Option("Tokyo"))
    val m    = mount(div(p(id -> "combobox-outside", "Outside"), combobox(city)))
    field(m).focus()
    fireEvent.input(field(m), "")
    settle().flatMap(_ => Playwright.click("#combobox-outside")).map(_ => city.get shouldBe None)
  }

  test("a mouse opens the list and chooses, but a click on the label only moves the focus") {
    val city = Rx.variable(Option.empty[String])
    val m    = mount(Field("City", combobox(city))(id -> "combobox-mouse"))
    Playwright
      .click("#combobox-mouse label")
      .flatMap { _ =>
        dom.document.activeElement shouldBe field(m)
        options shouldBe empty
        Playwright.click("#combobox-mouse input")
      }
      .flatMap { _ =>
        options shouldBe cities
        Playwright.click(s"${openPopup} [role=option]:nth-child(4)")
      }
      .map { _ =>
        city.get shouldBe Some("Tokyo")
        dom.document.activeElement shouldBe field(m)
      }
  }

  test("typing replaces the chosen label however the field was reached") {
    val m = mount(Field("City", combobox(Rx.variable(Option("Tokyo"))))(id -> "combobox-replace"))
    Playwright
      .click("#combobox-replace label")
      .flatMap(_ => Playwright.press("l"))
      .flatMap { _ =>
        field(m).value shouldBe "l"
        Playwright.press("Enter")
      }
      .flatMap(_ => Playwright.press("ArrowDown"))
      .flatMap(_ => Playwright.press("b"))
      .flatMap { _ =>
        field(m).value shouldBe "b"
        Playwright.press("Escape")
      }
      .flatMap(_ => Playwright.press("t"))
      .map(_ => field(m).value shouldBe "t")
  }

  test("a long list shrinks to the room beside the field") {
    // Other test classes share the page, so the stylesheet goes away with this test
    val stylesheet = dom.document.createElement("style")
    stylesheet.textContent = UniUiCss.text
    dom.document.head.appendChild(stylesheet)
    val m = mount(
      div(
        styleAttr -> s"position: fixed; left: 0; top: ${dom.window.innerHeight / 2 - 16}px",
        Combobox(Rx.variable(Option(1)), options = (1 to 90).toSeq, optionLabel = i => s"Item ${i}")
          .withLimit(50)
      )
    )
    key(m, "ArrowDown")
    settle()
      .map { _ =>
        val list = all(openPopup).head.getBoundingClientRect()
        (list.top >= 0) shouldBe true
        (list.bottom <= dom.window.innerHeight) shouldBe true
        // How many are left out stays in view
        val line = all(s"${openPopup} [role=status]").head.getBoundingClientRect()
        (line.bottom <= list.bottom) shouldBe true
      }
      .transformRx { result =>
        dom.document.head.removeChild(stylesheet)
        Rx.fromTry(result)
      }
  }

  test("typing in a scrolled list scrolls to the first match") {
    val m = mount(
      Combobox(Rx.variable(Option(90)), options = (1 to 100).toSeq, optionLabel = i => s"Item ${i}")
    )
    key(m, "ArrowDown")
    settle().map { _ =>
      val list = all(openPopup).head.asInstanceOf[dom.HTMLElement]
      list.style.maxHeight = "200px"
      list.style.setProperty("overflow-y", "auto")
      list.scrollTop = 1000
      fireEvent.input(field(m), "item")
      active shouldBe Seq("Item 1")
      (list.scrollTop < 100) shouldBe true
    }
  }

  test("a press that leaves the field doesn't make a click on the label open the list") {
    val m = mount(
      Field("City", combobox(Rx.variable(Option.empty[String])))(id -> "combobox-press")
    )
    fireEvent.pointerDown(field(m))
    Playwright.click("#combobox-press label").map(_ => options shouldBe empty)
  }

  test("closing during the first search doesn't say that nothing matches") {
    val m = mount(
      Combobox.search(Rx.variable(Option.empty[String]), optionLabel = (s: String) => s)(_ =>
        pause(5000).map(_ => cities)
      )
    )
    key(m, "ArrowDown")
    val line = all(s"${openPopup} [role=status]").head
    field(m).focus()
    field(m).blur()
    line.textContent shouldBe "Searching…"
  }

  test("a refused choice keeps the old one") {
    val city = Rx.variable(Option("Tokyo"))
    val m    = mount(combobox(city).onChange(_.cancel()))
    fireEvent.input(field(m), "berlin")
    key(m, "Enter")
    city.get shouldBe Some("Tokyo")
    field(m).value shouldBe "Tokyo"
  }

  test("no match says so, and a long list says how many are left out") {
    val n = Rx.variable(Option(150))
    val m = mount(
      Combobox(n, options = (1 to 200).toSeq, optionLabel = i => s"Item ${i}").withLimit(10)
    )
    key(m, "ArrowDown")
    options.size shouldBe 10
    // The chosen option comes after the limit, but is in view
    active shouldBe Seq("Item 150")
    status shouldContain "190 more"
    fireEvent.input(field(m), "zzz")
    options shouldBe empty
    status shouldBe "No matches"
    key(m, "Enter")
    n.get shouldBe Some(150)
  }

  test("composed text filters the list once it is committed") {
    val m = mount(
      Combobox(Rx.variable(Option.empty[String]), options = Seq("東京", "大阪"), optionLabel = s => s)
    )
    key(m, "ArrowDown")
    field(m).dispatchEvent(dom.Event("compositionstart"))
    fireEvent.input(field(m), "とう")
    options.size shouldBe 2
    fireEvent.input(field(m), "東")
    field(m).dispatchEvent(dom.Event("compositionend"))
    options shouldBe Seq("東京")
  }

  test("options that change while the list is open show up") {
    val xs = Rx.variable(Seq("a"))
    val m  = mount(Combobox(Rx.variable(Option.empty[String]), options = xs, optionLabel = s => s))
    key(m, "ArrowDown")
    xs := Seq("a", "b")
    options shouldBe Seq("a", "b")
    key(m, "ArrowDown")
    key(m, "ArrowDown")
    active shouldBe Seq("b")
    xs := Seq("z", "a", "b")
    active shouldBe Seq("b")
  }

  test("a search waits for a pause, and old results can't be chosen") {
    val city    = Rx.variable(Option.empty[String])
    var asked   = Seq.empty[String]
    var answers = Map.empty[String, RxVar[Option[Seq[String]]]]
    val m       = mount(
      Combobox.search(city, optionLabel = (s: String) => s) { q =>
        asked :+= q
        val a = Rx.variable(Option.empty[Seq[String]])
        answers += q -> a
        a.filter(_.isDefined).map(_.get)
      }
    )
    key(m, "ArrowDown")
    asked shouldBe Seq("")
    status shouldBe "Searching…"
    answers("") := Some(cities)
    options shouldBe cities
    fireEvent.input(field(m), "t")
    fireEvent.input(field(m), "to")
    pause(300).map { _ =>
      asked shouldBe Seq("", "to")
      // The old rows stay, faded
      options shouldBe cities
      key(m, "Enter")
      fireEvent.click(all(s"${openPopup} [role=option]").head)
      city.get shouldBe None
      // Enter leaves the running search alone
      asked shouldBe Seq("", "to")
      answers("to") := Some(Seq("Tokyo", "Toronto"))
      options shouldBe Seq("Tokyo", "Toronto")
      key(m, "Enter")
      city.get shouldBe Some("Tokyo")
    }
  }

  test("a late answer to an old text is dropped") {
    val first = Rx.variable(Option.empty[Seq[String]])
    val m     = mount(
      Combobox.search(Rx.variable(Option.empty[String]), optionLabel = (s: String) => s) { q =>
        if q.isEmpty then
          first.filter(_.isDefined).map(_.get)
        else
          Rx.const(Seq("New"))
      }
    )
    key(m, "ArrowDown")
    fireEvent.input(field(m), "n")
    key(m, "Enter")
    options shouldBe Seq("New")
    first := Some(Seq("Old"))
    options shouldBe Seq("New")
  }

  test("a failed search shows a message, and Enter tries again") {
    val city = Rx.variable(Option.empty[String])
    var up   = false
    val m    = mount(
      Combobox
        .search(city, optionLabel = (s: String) => s) { _ =>
          if up then
            Rx.const(cities)
          else
            Rx.exception(Exception("offline"))
        }
        .withFailedText(e => s"Failed: ${e.getMessage}")
    )
    key(m, "ArrowDown")
    status shouldBe "Failed: offline"
    up = true
    key(m, "Enter")
    options shouldBe cities
    city.get shouldBe None
  }

  test("a combobox works in a field and follows its pattern") {
    val m = mount(Field("City", combobox(Rx.variable(Option.empty[String]))))
    m.get("label").getAttribute("for") shouldBe field(m).id
    key(m, "ArrowDown")
    settle().flatMap(_ => checkPattern(field(m), AriaPattern.Combobox).map(_ shouldBe empty))
  }

  test("an agent finds an option past the items a snapshot lists") {
    val n = Rx.variable(Option.empty[Int])
    mount(
      Combobox(n, options = (1 to 300).toSeq, optionLabel = i => s"Item ${i}").withLabel("Item")
    )
    val agent = UiAgent.install()
    val ref   = "combobox:item"
    agent
      .act(ref, "search", Some("item 250"))
      .flatMap { r =>
        r.status shouldBe ActStatus.Applied
        r.node.get.items.map(_.label) shouldBe Seq("Item 250")
        agent.act(ref, "select", Some("Item 250"))
      }
      .flatMap { r =>
        r.status shouldBe ActStatus.Applied
        n.get shouldBe Some(250)
        options shouldBe empty
        agent.act(ref, "clear")
      }
      .map { _ =>
        n.get shouldBe None
        agent.uninstall()
      }
  }

  test("an agent's empty search doesn't clear the choice when a person leaves the field") {
    val city  = Rx.variable(Option("Tokyo"))
    val m     = mount(combobox(city).withLabel("City"))
    val agent = UiAgent.install()
    field(m).focus()
    agent
      .act("combobox:city", "search", Some(""))
      .map { _ =>
        agent.uninstall()
        field(m).blur()
        city.get shouldBe Some("Tokyo")
        field(m).value shouldBe "Tokyo"
      }
  }

  test("an agent can choose a search result after the list closes") {
    val city = Rx.variable(Option.empty[String])
    val m    = mount(
      Combobox
        .search(city, optionLabel = (s: String) => s)(q => Rx.const(cities.filter(_.startsWith(q))))
        .withLabel("City")
    )
    val agent = UiAgent.install()
    field(m).focus()
    agent
      .act("combobox:city", "search", Some("To"))
      .flatMap { _ =>
        field(m).blur()
        options shouldBe empty
        agent.act("combobox:city", "select", Some("Toronto"))
      }
      .map { r =>
        agent.uninstall()
        r.status shouldBe ActStatus.Applied
        city.get shouldBe Some("Toronto")
      }
  }

  test("an agent's search ends when the choice is cleared meanwhile") {
    val city = Rx.variable(Option("Tokyo"))
    mount(
      Combobox
        .search(city, optionLabel = (s: String) => s)(_ => pause(5000).map(_ => cities))
        .withLabel("City")
    )
    val agent  = UiAgent.install()
    var result = Option.empty[ActResult]
    agent.act("combobox:city", "search", Some("L")).run(r => result = Some(r))
    result shouldBe None
    agent
      .act("combobox:city", "clear")
      .map { _ =>
        agent.uninstall()
        city.get shouldBe None
        result.map(_.status) shouldBe Some(ActStatus.Refused)
      }
  }

  test("an agent's search ends when the results are in") {
    var fails = false
    mount(
      Combobox
        .search(Rx.variable(Option.empty[String]), optionLabel = (s: String) => s) { q =>
          pause(30).map { _ =>
            if fails then
              throw Exception("offline")
            else
              cities.filter(_.startsWith(q))
          }
        }
        .withLabel("City")
    )
    val agent = UiAgent.install()
    agent
      .act("combobox:city", "search", Some("To"))
      .flatMap { r =>
        r.node.get.items.map(_.label) shouldBe Seq("Tokyo", "Toronto")
        fails = true
        agent.act("combobox:city", "search", Some("L"))
      }
      .map { r =>
        agent.uninstall()
        r.status shouldBe ActStatus.Refused
        r.message shouldContain "failed"
      }
  }

end ComboboxTest
