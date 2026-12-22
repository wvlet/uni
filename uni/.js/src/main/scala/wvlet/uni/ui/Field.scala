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
import wvlet.uni.dom.all
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.base.Ids

import scala.language.implicitConversions
import scala.scalajs.js

/**
  * A control with a visible label above it and, optionally, a description and an error message.
  *
  * {{{
  *   val email = Rx.variable("")
  *   Field("Email", Input(email))
  *     .withDescription("We only use it to sign you in")
  *     .withError(email.map(e => Option.when(e.nonEmpty && !e.contains("@"))("Enter an email address")))
  * }}}
  *
  * The field connects the texts to the one control inside `control`: a uni-ui control, or a plain
  * `input`, `select`, or `textarea`. Screen readers then read the label as its name, and the
  * description and the error with it. A name the control sets itself, such as with `withLabel`,
  * wins over the label. While an error shows, the control has `aria-invalid="true"`. A control in a
  * field inside this one belongs to that inner field.
  *
  * The root is `div.uni-field`, which has `data-invalid` while an error shows.
  */
class Field(
    label: DomNode,
    control: RxElement,
    description: Option[DomNode] = None,
    error: Rx[Option[String]] = Rx.const(None)
) extends RxElement:
  private val fieldId       = Ids.next("uni-field")
  private val labelId       = s"${fieldId}-label"
  private val descriptionId = s"${fieldId}-description"
  private val errorId       = s"${fieldId}-error"
  // The latest message. `error` is subscribed once, since each subscription runs its whole pipeline
  private val shown: RxVar[Option[String]] = Rx.variable(None)

  /** A hint under the label that is always in view. */
  def withDescription(d: DomNode): Field = Field(label, control, Some(d), error)
  def noDescription(): Field             = Field(label, control, None, error)

  /** The message to show under the control, or `None` while its value is fine. */
  def withError(e: Rx[Option[String]]): Field = Field(label, control, description, e)
  def noError(): Field                        = withError(Rx.const(None))

  /** Keeps the attributes that connect the control to the field's texts. */
  private object wiring extends DomRef[dom.Element]:
    private var root: Option[dom.Element]              = None
    private var wired: Option[dom.Element]             = None
    private var observer: Option[dom.MutationObserver] = None
    private var following: Cancelable                  = Cancelable.empty
    // What the control itself says in aria-invalid, such as from its withInvalid
    private var ownInvalid = false

    override def set(el: dom.Element): Unit =
      super.set(el)
      root = Some(el)
      // The control may render later, be replaced, or rewrite these attributes at any time
      val o = dom.MutationObserver((records, _) => update(records))
      o.observe(
        el,
        new dom.MutationObserverInit:
          childList = true
          subtree = true
          attributes = true
          attributeFilter = js.Array("aria-invalid", "aria-describedby")
      )
      observer = Some(o)
      // Connect the label now: `error` may emit much later, or never
      update(js.Array())
      following = error.subscribe { e =>
        shown := e.filter(_.nonEmpty)
        update(o.takeRecords())
      }

    override def clear(): Unit =
      super.clear()
      following.cancel
      observer.foreach(_.disconnect())
      observer = None
      root = None
      wired = None
      shown := None

    private def update(records: js.Array[dom.MutationRecord]): Unit = root.foreach { el =>
      val found = FieldControl.controlIn(el)
      if found.exists(f => !wired.exists(_ eq f)) then
        ownInvalid = found.exists(isInvalid)
      else if records.exists(r => r.attributeName == "aria-invalid" && wired.exists(_ eq r.target))
      then
        ownInvalid = wired.exists(isInvalid)
      wired = found
      found.foreach(connect(el, _))
      // Drop the records of our own writes, so that the next ones are the control's
      observer.foreach(_.takeRecords())
    }

    private def errorShown: Boolean = shown.get.isDefined

    private def isInvalid(el: dom.Element): Boolean = el.getAttribute("aria-invalid") == "true"

    private def connect(el: dom.Element, control: dom.Element): Unit =
      if FieldControl.isLabelable(control) then
        if control.id.isEmpty then
          control.id = s"${fieldId}-control"
        Option(el.querySelector(s"#${labelId}")).foreach(setAttr(_, "for", control.id))
      else if !control.hasAttribute("aria-label") && !control.hasAttribute("aria-labelledby") then
        control.setAttribute("aria-labelledby", labelId)

      val others = Option(control.getAttribute("aria-describedby"))
        .toSeq
        .flatMap(_.split("\\s+"))
        .filter(id => id.nonEmpty && id != descriptionId && id != errorId)
      val ids = others ++ description.map(_ => descriptionId) ++ Option.when(errorShown)(errorId)
      if ids.nonEmpty then
        setAttr(control, "aria-describedby", ids.mkString(" "))
      else
        control.removeAttribute("aria-describedby")

      if errorShown || ownInvalid then
        setAttr(control, "aria-invalid", "true")
      else if control.hasAttribute("aria-invalid") then
        setAttr(control, "aria-invalid", "false")

    end connect

    private def setAttr(el: dom.Element, name: String, v: String): Unit =
      if el.getAttribute(name) != v then
        el.setAttribute(name, v)

  end wiring

  override def render: RxElement = div(
    cls             -> "uni-field",
    data("slot")    -> "field",
    data("invalid") -> shown.map(e => Option.when(e.isDefined)("true")),
    all.label(id -> labelId, cls -> "uni-field__label", data("slot") -> "field-label", label),
    description
      .map(d =>
        div(
          id           -> descriptionId,
          cls          -> "uni-field__description",
          data("slot") -> "field-description",
          d
        )
      )
      .getOrElse(DomNode.empty),
    div(cls -> "uni-field__control", data("slot") -> "field-control", control),
    // Always there, so screen readers announce a message that appears in it
    div(
      id           -> errorId,
      cls          -> "uni-field__error",
      data("slot") -> "field-error",
      ariaLive     -> "polite",
      shown.map(_.getOrElse(""))
    ),
    // Last, once the label and the control are in place
    wiring.binding
  )

end Field

// Not a companion: a private one would hide the constructor of Field from apps
private object FieldControl:
  private val composite = "[role=radiogroup], [role=slider], [role=combobox], [role=textbox]"
  private val native    = "input:not([type=hidden]), select, textarea"

  /** The control a field is for. A button, such as a [[Select]], counts when nothing else does. */
  def controlIn(field: dom.Element): Option[dom.Element] =
    def first(selector: String): Option[dom.Element] =
      val found = field.querySelectorAll(
        selector.split(", ").map(s => s"[data-slot=field-control] ${s}").mkString(", ")
      )
      // A field inside this one owns its control
      (0 until found.length).map(found(_)).find(_.closest("[data-slot=field]") eq field)
    first(s"${composite}, ${native}").orElse(first("button"))

  /** Whether `<label for>` can name the element. */
  def isLabelable(el: dom.Element): Boolean = Set("input", "select", "textarea", "button").contains(
    el.tagName.toLowerCase
  )
