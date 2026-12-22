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
import wvlet.uni.test.empty
import wvlet.uni.test.playwright.Playwright
import wvlet.uni.ui.agent.*

import scala.language.implicitConversions

class FormControlTest extends DomTestSupport:

  private def box(m: Mounted, selector: String = "input"): dom.html.Input = m
    .get(selector)
    .asInstanceOf[dom.html.Input]

  private def attr(el: dom.Element, name: String): Option[String] = Option(el.getAttribute(name))

  test("a checkbox follows its variable, and a click on its label changes it") {
    val on = Rx.variable(false)
    val m  = mount(Checkbox(on, label = "I agree"))
    box(m).checked shouldBe false
    on := true
    box(m).checked shouldBe true
    fireEvent.click(m.get(".uni-checkbox__label"))
    on.get shouldBe false
    box(m).checked shouldBe false
  }

  test("a refused change leaves the checkbox as it was") {
    val on   = Rx.variable(false)
    var seen = Seq.empty[(String, Any, ChangeReason)]
    val m    = mount(
      Checkbox(on, label = "I agree").onChange { d =>
        seen :+= (d.key, d.value, d.reason)
        d.cancel()
      }
    )
    fireEvent.click(box(m))
    seen shouldBe Seq(("checked", true, ChangeReason.Press))
    on.get shouldBe false
    box(m).checked shouldBe false
  }

  test("a mixed checkbox shows neither state, and a click makes it checked") {
    val all   = Rx.variable(false)
    val mixed = Rx.variable(true)
    val m     = mount(
      Checkbox(all, label = "Select all").withMixed(mixed).onChange(_ => mixed := false)
    )
    def indeterminate = box(m).asInstanceOf[scala.scalajs.js.Dynamic].indeterminate
    (indeterminate: Any) shouldBe true
    fireEvent.click(box(m))
    all.get shouldBe true
    (indeterminate: Any) shouldBe false
    mixed := true
    (indeterminate: Any) shouldBe true
  }

  test("a refused click keeps a mixed checkbox mixed") {
    val all = Rx.variable(false)
    val m   = mount(Checkbox(all, label = "All").withMixed(Rx.const(true)).onChange(_.cancel()))
    fireEvent.click(box(m))
    all.get shouldBe false
    (box(m).asInstanceOf[scala.scalajs.js.Dynamic].indeterminate: Any) shouldBe true
  }

  test("a switch has the switch role and follows its disabled Rx") {
    val on  = Rx.variable(true)
    val off = Rx.variable(true)
    val m   = mount(Switch(on, label = "Notifications").withDisabled(off))
    box(m).getAttribute("role") shouldBe "switch"
    fireEvent.click(m.get(".uni-switch"))
    on.get shouldBe true
    off := false
    fireEvent.click(m.get(".uni-switch"))
    on.get shouldBe false
  }

  test("changes tell a key press from a pointer") {
    val on      = Rx.variable(false)
    var sources = Seq.empty[ChangeSource]
    val m       = mount(
      Switch(on, label = "Sync").onChange(d => sources :+= d.source)(id -> "form-control-source")
    )
    box(m).focus()
    Playwright
      .press("Space")
      .flatMap(_ => Playwright.click("#form-control-source .uni-switch__label"))
      .map { _ =>
        sources shouldBe Seq(ChangeSource.Keyboard, ChangeSource.Pointer)
        on.get shouldBe false
      }
  }

  private val plans = Seq("free", "team", "enterprise")

  private def radios(m: Mounted): Seq[dom.html.Input] = m
    .queryAll("input[type=radio]")
    .map(_.asInstanceOf[dom.html.Input])

  test("a radio group checks the chosen option and follows its variable") {
    val plan = Rx.variable("team")
    val m = mount(RadioGroup(plan, options = plans, optionLabel = _.capitalize).withLabel("Plan"))
    radios(m).map(_.checked) shouldBe Seq(false, true, false)
    fireEvent.click(m.queryAll(".uni-radio__label")(2))
    plan.get shouldBe "enterprise"
    plan := "free"
    radios(m).map(_.checked) shouldBe Seq(true, false, false)
  }

  test("a radio group can start with nothing chosen") {
    val plan = Rx.variable(Option.empty[String])
    val m    = mount(
      RadioGroup(plan, options = plans.map(Option(_)), optionLabel = _.getOrElse("")).withLabel(
        "Plan"
      )
    )
    radios(m).exists(_.checked) shouldBe false
    fireEvent.click(radios(m)(1))
    plan.get shouldBe Some("team")
  }

  test("a refused choice puts the check back") {
    val plan = Rx.variable("free")
    val m    = mount(
      RadioGroup(plan, options = plans, optionLabel = s => s).withLabel("Plan").onChange(_.cancel())
    )
    fireEvent.click(radios(m)(2))
    plan.get shouldBe "free"
    radios(m).map(_.checked) shouldBe Seq(true, false, false)
  }

  test("a refused arrow key keeps the focus on the checked option") {
    val plan = Rx.variable("free")
    val m    = mount(
      RadioGroup(plan, options = plans, optionLabel = s => s)
        .withLabel("Plan")
        .onChange(d =>
          if d.value == "team" then
            d.cancel()
        )
    )
    radios(m).head.focus()
    Playwright
      .press("ArrowDown")
      .flatMap { _ =>
        plan.get shouldBe "free"
        (dom.document.activeElement eq radios(m).head) shouldBe true
        // Up from the first option wraps to the last
        Playwright.press("ArrowUp")
      }
      .map(_ => plan.get shouldBe "enterprise")
  }

  test("a slider moves with keys, clamps to its range, and reports each step") {
    val volume  = Rx.variable(50.0)
    var reasons = Seq.empty[ChangeReason]
    val m       = mount(
      Slider(volume)
        .withRange(0, 60)
        .withStep(5)
        .withLabel("Volume")
        .withValueText(v => s"${v}%")
        .onChange(d => reasons :+= d.reason)
    )
    box(m).value shouldBe "50"
    attr(box(m), "aria-valuetext") shouldBe Some("50%")
    box(m).focus()
    Playwright
      .press("ArrowRight")
      .flatMap { _ =>
        volume.get shouldBe 55.0
        attr(box(m), "aria-valuetext") shouldBe Some("55%")
        Playwright.press("End")
      }
      .map { _ =>
        volume.get shouldBe 60.0
        reasons.distinct shouldBe Seq(ChangeReason.NavigationKey)
        volume := 10
        box(m).value shouldBe "10"
      }
  }

  test("a refused step puts the slider back") {
    val volume = Rx.variable(20.0)
    val m      = mount(Slider(volume).withLabel("Volume").onChange(_.cancel()))
    fireEvent.input(box(m), "70")
    volume.get shouldBe 20.0
    box(m).value shouldBe "20"
  }

  test("one drag of a slider is one undo entry") {
    val volume  = Rx.variable(20.0)
    val m       = mount(Slider(volume).withLabel("Volume"))
    val history = UiHistory.record()
    try
      fireEvent.pointerDown(box(m))
      Seq("30", "40", "50").foreach(fireEvent.input(box(m), _))
      history.entries.size shouldBe 1
      fireEvent.pointerDown(box(m))
      fireEvent.input(box(m), "80")
      val Seq(first, second) = history.entries: @unchecked
      history.undo(second)
      volume.get shouldBe 50.0
      history.undo(first)
      volume.get shouldBe 20.0
      box(m).value shouldBe "20"
    finally
      history.close()
  }

  private def describedBy(m: Mounted, el: dom.Element): Seq[String] = attr(el, "aria-describedby")
    .toSeq
    .flatMap(_.split(" "))
    .map(id => m.get(s"#${id}").textContent)

  test("a field names and describes its control, and its error marks the control invalid") {
    val email = Rx.variable("")
    val m     = mount(
      Field("Email", Input(email))
        .withDescription("For sign-in")
        .withError(email.map(e => Option.when(e == "x")("Enter an email address")))
    )
    val el = box(m)
    m.get("label").getAttribute("for") shouldBe el.id
    describedBy(m, el) shouldBe Seq("For sign-in")
    attr(el, "aria-invalid") shouldBe Some("false")
    fireEvent.input(el, "x")
    describedBy(m, el) shouldBe Seq("For sign-in", "Enter an email address")
    attr(el, "aria-invalid") shouldBe Some("true")
    m.get(".uni-field").getAttribute("data-invalid") shouldBe "true"
    fireEvent.input(el, "ok")
    describedBy(m, el) shouldBe Seq("For sign-in")
    attr(el, "aria-invalid") shouldBe Some("false")
  }

  test("a control is invalid while its field or its own withInvalid says so") {
    val own   = Rx.variable(false)
    val error = Rx.variable(Option("Required"))
    val m     = mount(Field("Name", Input(Rx.variable("")).withInvalid(own)).withError(error))
    val el    = box(m)
    attr(el, "aria-invalid") shouldBe Some("true")
    own := true
    own := false
    settle().flatMap { _ =>
      // The input wrote "false", but the field's error still shows
      attr(el, "aria-invalid") shouldBe Some("true")
      own   := true
      error := None
      attr(el, "aria-invalid") shouldBe Some("true")
      own := false
      settle().map(_ => attr(el, "aria-invalid") shouldBe Some("false"))
    }
  }

  test("a field names a radio group, a select, and a plain input") {
    val m = mount(
      div(
        Field("Plan", RadioGroup(Rx.variable("free"), options = plans, optionLabel = s => s)),
        Field("Region", Select(Rx.variable("a"), options = Seq("a", "b"), optionLabel = s => s)),
        Field("Date", input(tpe -> "date")),
        Field("Hidden", Input(Rx.variable("")).withLabel("Own name"))
      )
    )
    val fields = m.queryAll(".uni-field")
    val group  = fields.head.querySelector("[role=radiogroup]")
    m.get(s"#${group.getAttribute("aria-labelledby")}").textContent shouldBe "Plan"
    def labelTarget(i: Int) = fields(i).querySelector("label").getAttribute("for")
    labelTarget(1) shouldBe fields(1).querySelector("button").id
    labelTarget(2) shouldBe fields(2).querySelector("input").id
    attr(fields(3).querySelector("input"), "aria-label") shouldBe Some("Own name")
  }

  test("a field follows a control that is replaced") {
    val multi = Rx.variable(false)
    val text  = Rx.variable("")
    val m     = mount(
      Field(
        "Note",
        div(
          multi.map(b =>
            if b then
              Textarea(text)
            else
              Input(text)
          )
        )
      ).withDescription("Optional")
    )
    multi := true
    settle().map { _ =>
      val el = m.get("textarea")
      m.get("label").getAttribute("for") shouldBe el.id
      describedBy(m, el) shouldBe Seq("Optional")
    }
  }

  test("a field connects its control before the error first emits, and subscribes to it once") {
    var runs    = 0
    val pending = Rx.variable("").filter(_.nonEmpty).map(Option(_))
    val m       = mount(
      Field("Name", Input(Rx.variable(""))).withDescription("Required").withError(pending)
    )
    m.get("label").getAttribute("for") shouldBe box(m).id
    describedBy(m, box(m)) shouldBe Seq("Required")
    mount(
      Field("Name", Input(Rx.variable(""))).withError(
        Rx.variable("Taken")
          .map { e =>
            runs += 1
            Option(e)
          }
      )
    )
    runs shouldBe 1
  }

  test("a field inside another field keeps its own control") {
    val error = Rx.variable(Option("Required"))
    val m     = mount(
      Field(
        "Address",
        div(Field("Street", Input(Rx.variable(""))).withDescription("With number").withError(error))
      ).withDescription("Where you live")
    )
    settle().flatMap { _ =>
      describedBy(m, box(m)) shouldBe Seq("With number", "Required")
      m.queryAll("label").map(attr(_, "for")) shouldBe Seq(None, Some(box(m).id))
      error := None
      settle().map(_ => attr(box(m), "aria-invalid") shouldBe Some("false"))
    }
  }

  test("a drag through values with the same text is undone to where it started") {
    val volume = Rx.variable(10.0)
    val m      = mount(
      Slider(volume)
        .withLabel("Volume")
        .withValueText(v =>
          if v < 34 then
            "Low"
          else
            "High"
        )
    )
    val history = UiHistory.record()
    try
      fireEvent.pointerDown(box(m))
      Seq("20", "30", "40").foreach(fireEvent.input(box(m), _))
      history.entries.size shouldBe 1
      history.undo(history.entries.head)
      volume.get shouldBe 10.0
    finally
      history.close()
  }

  test("Space chooses a radio, and an arrow key moves the choice") {
    val plan    = Rx.variable(Option.empty[String])
    var reasons = Seq.empty[ChangeReason]
    val m       = mount(
      RadioGroup(plan, options = plans.map(Option(_)), optionLabel = _.getOrElse(""))
        .withLabel("Plan")
        .onChange(d => reasons :+= d.reason)
    )
    radios(m).head.focus()
    Playwright
      .press("Space")
      .flatMap(_ => Playwright.press("ArrowDown"))
      .map { _ =>
        plan.get shouldBe Some("team")
        reasons shouldBe Seq(ChangeReason.ItemPress, ChangeReason.NavigationKey)
      }
  }

  test("an agent gets only the action that changes a mixed checkbox") {
    mount(Checkbox(Rx.variable(false), label = "All files").withMixed(Rx.const(true)))
    val agent = UiAgent.install()
    val node  = agent.snapshot().flatMap(_.flatten).head
    agent.uninstall()
    node.value shouldBe Some("mixed")
    node.actions.map(_.name) shouldBe Seq("check")
  }

  test("an agent reads and sets the form controls") {
    val agree  = Rx.variable(false)
    val sync   = Rx.variable(true)
    val plan   = Rx.variable("free")
    val volume = Rx.variable(50.0)
    val locked = Rx.variable(false)
    mount(
      div(
        Checkbox(agree, label = "I agree"),
        Switch(sync, label = "Sync").withDisabled(locked),
        Field("Plan", RadioGroup(plan, options = plans, optionLabel = _.capitalize)),
        Field("Volume", Slider(volume).withStep(10))
      )
    )
    val agent                                                      = UiAgent.install()
    def act(ref: String, action: String, v: Option[String] = None) = agent
      .act(ref, action, v)
      .map(_.status)
    val nodes = agent.snapshot().flatMap(_.flatten)
    nodes.map(n => (n.ref, n.value)) shouldBe
      Seq(
        "checkbox:i-agree" -> Some("unchecked"),
        "switch:sync"      -> Some("on"),
        "radiogroup:plan"  -> Some("Free"),
        "slider:volume"    -> Some("50")
      )
    act("checkbox:i-agree", "check")
      .flatMap { s =>
        s shouldBe ActStatus.Applied
        agree.get shouldBe true
        act("switch:sync", "turnOff")
      }
      .flatMap { _ =>
        sync.get shouldBe false
        locked := true
        act("switch:sync", "turnOn")
      }
      .flatMap { s =>
        s shouldBe ActStatus.Refused
        act("radiogroup:plan", "select", Some("Team"))
      }
      .flatMap { _ =>
        plan.get shouldBe "team"
        act("slider:volume", "setValue", Some("500"))
      }
      .flatMap { s =>
        s shouldBe ActStatus.Refused
        act("slider:volume", "setValue", Some("72"))
      }
      .map { s =>
        s shouldBe ActStatus.Applied
        volume.get shouldBe 70.0
        agent.uninstall()
      }
  }

  test("the radio group and the slider follow their ARIA patterns") {
    val m = mount(
      div(
        Field("Plan", RadioGroup(Rx.variable("free"), options = plans, optionLabel = s => s)),
        Field("Volume", Slider(Rx.variable(1.0)))
      )
    )
    checkPattern(m.get("[role=radiogroup]"), AriaPattern.RadioGroup).flatMap { vs =>
      vs shouldBe empty
      checkPattern(m.get(".uni-slider"), AriaPattern.Slider).map(_ shouldBe empty)
    }
  }

end FormControlTest
