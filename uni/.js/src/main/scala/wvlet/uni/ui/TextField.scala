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
import wvlet.uni.dom.AnyRealm
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentDom, AgentInputError, AgentRegistry}

import scala.language.implicitConversions

/** Attributes shared by [[Input]] and [[Textarea]]. */
private[ui] def fieldModifiers(
    placeholderText: Option[String],
    label: Option[String],
    invalid: Rx[Boolean],
    disabledState: Rx[Boolean],
    readOnlyState: Rx[Boolean]
): Seq[DomNode] = Seq(
  placeholderText.map(p => placeholder -> p).getOrElse(DomNode.empty),
  label.map(l => ariaLabel -> l).getOrElse(DomNode.empty),
  ariaInvalid -> invalid.map(_.toString),
  disabled    -> disabledState,
  readonly    -> readOnlyState
)

/**
  * Binds a text field to `text` through the change gate. Typing writes `text` once `onChange`
  * accepts it; a refused edit puts the field back. During an IME composition the text stays a draft
  * in the field and goes through `onChange` once the composition ends.
  */
private class GatedText(text: RxVar[String], handler: () => ChangeHandler):
  private var composing             = false
  private var following: Cancelable = Cancelable.empty
  private val gated                 = GatedVar(
    text,
    "value",
    handler,
    () => ChangeCause.ambientOr(ChangeCause(ChangeReason.Input, ChangeSource.Keyboard)),
    () => composing
  )

  private def restore(target: dom.EventTarget): Unit =
    target match
      case AnyRealm.HTMLInputElement(f) if f.value != gated.get =>
        f.value = gated.get
      case AnyRealm.HTMLTextAreaElement(f) if f.value != gated.get =>
        f.value = gated.get
      case _ =>

  /** Follow app writes to `text` while the field is mounted. */
  def mount(): Unit =
    following.cancel
    following = gated.follow()

  def unmount(): Unit =
    following.cancel
    following = Cancelable.empty

  private object agentBinding extends AgentBinding:
    override def kind: String                 = "textfield"
    override def value: Option[String]        = Some(gated.get)
    override def states: Seq[AnyRef]          = Seq(text)
    override def changeHandler: ChangeHandler = handler()
    override def readOnly: Boolean            = element.exists(AgentDom.isReadOnly)
    override def actions: Seq[AgentAction]    = Seq(
      AgentAction.text("setText", "Replace the field's text") { v =>
        if element.exists(_.getAttribute("type") == "number") && v.nonEmpty &&
          !GatedText.isNumber(v)
        then
          throw AgentInputError(
            s"'${v}' is not a number. Write digits without grouping separators, such as 1499.5"
          )
        gated := v
      }
    )

  def modifiers: Seq[DomNode] = Seq(
    AgentRegistry.attach(agentBinding),
    value.bind(gated),
    EventListenerBinding("compositionstart", _ => composing = true),
    EventListenerBinding(
      "compositionend",
      e =>
        composing = false
        val field = e.currentTarget
        // Browsers differ on whether the last input event comes before or after compositionend.
        // When it comes after, it passes the gate itself, and this commit finds nothing new
        AnyRealm
          .windowOf(field.asInstanceOf[dom.Node])
          .setTimeout(
            () =>
              if !gated.commit() then
                restore(field),
            0
          )
    ),
    // Runs after the binding's own listener: put back an edit that onChange refused
    EventListenerBinding(
      "input",
      e =>
        if !composing then
          restore(e.currentTarget)
    )
  )

end GatedText

private object GatedText:
  // The HTML "valid floating-point number": what an `<input type="number">` keeps
  private val number = "-?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?".r

  def isNumber(s: String): Boolean = number.matches(s)

/**
  * A one-line text field bound to `text`: typing updates the variable, and setting the variable
  * updates the field.
  *
  * {{{
  *   val query = Rx.variable("")
  *   Input(query).withPlaceholder("Search chats").withLabel("Search")
  * }}}
  *
  * @param inputType
  *   the `type` attribute, such as `search`, `email`, or `password`
  */
class Input(
    text: RxVar[String],
    inputType: String = "text",
    placeholderText: Option[String] = None,
    label: Option[String] = None,
    invalid: Rx[Boolean] = Rx.const(false),
    disabledState: Rx[Boolean] = Rx.const(false),
    readOnlyState: Rx[Boolean] = Rx.const(false),
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      inputType: String = inputType,
      placeholderText: Option[String] = placeholderText,
      label: Option[String] = label,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      readOnlyState: Rx[Boolean] = readOnlyState,
      changeHandler: ChangeHandler = changeHandler
  ): Input = Input(
    text,
    inputType,
    placeholderText,
    label,
    invalid,
    disabledState,
    readOnlyState,
    changeHandler
  )

  /** Called before typed text reaches `text`; `cancel()` puts the field back. Key: `value`. */
  def onChange(f: ChangeHandler): Input = copy(changeHandler = f)

  private val field = GatedText(text, () => changeHandler)

  // Before the first render, so app writes right after mounting reach the field
  override def beforeRender: Unit  = field.mount()
  override def beforeUnmount: Unit = field.unmount()

  def withType(t: String): Input = copy(inputType = t)

  def withPlaceholder(p: String): Input = copy(placeholderText = Some(p))
  def noPlaceholder(): Input            = copy(placeholderText = None)

  /** The accessible name, for a field without a visible `<label>`. */
  def withLabel(l: String): Input = copy(label = Some(l))
  def noLabel(): Input            = copy(label = None)

  /** Mark the field invalid: sets `aria-invalid`, which `uni-ui.css` shows with a red border. */
  def withInvalid(i: Rx[Boolean]): Input  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): Input = copy(disabledState = d)
  def withDisabled(d: Boolean): Input     = withDisabled(Rx.const(d))

  /**
    * Show the text without letting people edit it: they can still select and copy it. Agents can't
    * edit it either.
    */
  def withReadOnly(r: Rx[Boolean]): Input = copy(readOnlyState = r)
  def withReadOnly(r: Boolean): Input     = withReadOnly(Rx.const(r))

  override def render: RxElement = input(
    tpe          -> inputType,
    cls          -> "uni-input",
    data("slot") -> "input",
    field.modifiers,
    fieldModifiers(placeholderText, label, invalid, disabledState, readOnlyState)
  )

end Input

/**
  * A multi-line text field bound to `text`.
  *
  * {{{
  *   Textarea(draft).withRows(4).withPlaceholder("Write a message")
  * }}}
  */
class Textarea(
    text: RxVar[String],
    rowCount: Int = 3,
    placeholderText: Option[String] = None,
    label: Option[String] = None,
    invalid: Rx[Boolean] = Rx.const(false),
    disabledState: Rx[Boolean] = Rx.const(false),
    readOnlyState: Rx[Boolean] = Rx.const(false),
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      rowCount: Int = rowCount,
      placeholderText: Option[String] = placeholderText,
      label: Option[String] = label,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      readOnlyState: Rx[Boolean] = readOnlyState,
      changeHandler: ChangeHandler = changeHandler
  ): Textarea = Textarea(
    text,
    rowCount,
    placeholderText,
    label,
    invalid,
    disabledState,
    readOnlyState,
    changeHandler
  )

  /** Called before typed text reaches `text`; `cancel()` puts the field back. Key: `value`. */
  def onChange(f: ChangeHandler): Textarea = copy(changeHandler = f)

  private val field = GatedText(text, () => changeHandler)

  // Before the first render, so app writes right after mounting reach the field
  override def beforeRender: Unit  = field.mount()
  override def beforeUnmount: Unit = field.unmount()

  def withRows(n: Int): Textarea = copy(rowCount = n)

  def withPlaceholder(p: String): Textarea = copy(placeholderText = Some(p))
  def noPlaceholder(): Textarea            = copy(placeholderText = None)

  def withLabel(l: String): Textarea = copy(label = Some(l))
  def noLabel(): Textarea            = copy(label = None)

  def withInvalid(i: Rx[Boolean]): Textarea  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): Textarea = copy(disabledState = d)
  def withDisabled(d: Boolean): Textarea     = withDisabled(Rx.const(d))

  /**
    * Show the text without letting people edit it: they can still select and copy it. Agents can't
    * edit it either.
    */
  def withReadOnly(r: Rx[Boolean]): Textarea = copy(readOnlyState = r)
  def withReadOnly(r: Boolean): Textarea     = withReadOnly(Rx.const(r))

  override def render: RxElement = textarea(
    cls          -> "uni-textarea",
    data("slot") -> "textarea",
    rows         -> rowCount.toString,
    field.modifiers,
    fieldModifiers(placeholderText, label, invalid, disabledState, readOnlyState)
  )

end Textarea
