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
import wvlet.uni.dom.{all, AnyRealm}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentDom, AgentRegistry}

import scala.language.implicitConversions
import scala.scalajs.js

/**
  * Whether the last input to a native control was a pointer or a key. The control's own `change`
  * and `input` events don't say.
  */
private[ui] class LastInput:
  private var last    = ChangeSource.Pointer
  private var lastKey = ""

  def source: ChangeSource = last

  /** Whether a key other than Space, such as an arrow, made the change. */
  def isNavigation: Boolean = last == ChangeSource.Keyboard && lastKey != " "

  def modifiers: Seq[DomNode] = Seq(
    EventListenerBinding("pointerdown", _ => last = ChangeSource.Pointer),
    EventListenerBinding(
      "keydown",
      e =>
        last = ChangeSource.Keyboard
        lastKey = e.asInstanceOf[dom.KeyboardEvent].key
    )
  )

end LastInput

/** The words agents read and use for a two-state control. */
private case class ToggleWords(
    kind: String,
    on: String,
    off: String,
    turnOn: String,
    turnOff: String
)

/**
  * Binds a native `<input type="checkbox">` to `state` through the change gate: a refused change
  * puts the box back.
  */
private class GatedToggle(
    state: RxVar[Boolean],
    mixed: Rx[Boolean],
    handler: () => ChangeHandler,
    words: ToggleWords
):
  private val lastInput             = LastInput()
  private var isMixed               = false
  private var following: Cancelable = Cancelable.empty

  // `indeterminate` is a DOM property with no attribute, so it is set through the element
  private object inputRef extends DomRef[dom.Element]:
    override def set(el: dom.Element): Unit =
      super.set(el)
      following.cancel
      following = mixed.subscribe { m =>
        isMixed = m
        showMixed(el)
      }

    override def clear(): Unit =
      super.clear()
      following.cancel
      following = Cancelable.empty

  private def showMixed(el: dom.Element): Unit =
    el.asInstanceOf[js.Dynamic].updateDynamic("indeterminate")(isMixed)

  private def write(on: Boolean, cause: ChangeCause): Unit = ChangeGate.write(
    state,
    "checked",
    on,
    cause,
    handler()
  )

  private object agentBinding extends AgentBinding:
    override def kind: String                 = words.kind
    override def states: Seq[AnyRef]          = Seq(state)
    override def changeHandler: ChangeHandler = handler()
    override def disabled: Boolean            = inputRef.current.exists(AgentDom.isDisabled)
    override def value: Option[String]        = Some(
      if isMixed then
        "mixed"
      else
        format(state.get)
    )

    override def format(v: Any): String =
      if v == true then
        words.on
      else
        words.off

    override def actions: Seq[AgentAction] =
      val cause = AgentAction.cause(ChangeReason.Press)
      // Also while mixed: writing the value `state` already has would change nothing
      Seq(
        Option.when(!state.get)(
          AgentAction(words.turnOn, s"Make it ${words.on}")(() => write(true, cause))
        ),
        Option.when(state.get)(
          AgentAction(words.turnOff, s"Make it ${words.off}")(() => write(false, cause))
        )
      ).flatten

  end agentBinding

  /**
    * For the component's root element: its text names it for agents, and a press on the label never
    * reaches the input as a pointer event.
    */
  def rootModifiers: Seq[DomNode] = AgentRegistry.attach(agentBinding) +: lastInput.modifiers

  def inputModifiers: Seq[DomNode] = Seq(
    tpe     -> "checkbox",
    checked -> state,
    inputRef.binding,
    EventListenerBinding(
      "change",
      _.currentTarget match
        case AnyRealm.HTMLInputElement(box) =>
          write(box.checked, ChangeCause(ChangeReason.Press, lastInput.source))
          // The browser has already flipped the box: show what the app's state says
          box.checked = state.get
          showMixed(box)
        case _ =>
    )
  )

end GatedToggle

/**
  * A box people tick, with its label beside it, bound to `state`. A click on the box or the label,
  * or Space, changes it.
  *
  * {{{
  *   val agreed = Rx.variable(false)
  *   Checkbox(agreed, label = "I agree to the terms")
  * }}}
  *
  * [[withMixed]] shows a dash instead of a tick, for a box that stands for several others. The root
  * is `label.uni-checkbox`, which holds a native `input.uni-checkbox__box` and
  * `span.uni-checkbox__label`.
  */
class Checkbox(
    state: RxVar[Boolean],
    label: DomNode,
    mixed: Rx[Boolean] = Rx.const(false),
    invalid: Rx[Boolean] = Rx.const(false),
    disabledState: Rx[Boolean] = Rx.const(false),
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      mixed: Rx[Boolean] = mixed,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler
  ): Checkbox = Checkbox(state, label, mixed, invalid, disabledState, changeHandler)

  private val toggle = GatedToggle(
    state,
    mixed,
    () => changeHandler,
    ToggleWords("checkbox", "checked", "unchecked", "check", "uncheck")
  )

  /** Called before the box changes; `cancel()` keeps it as it was. Key: `checked`. */
  def onChange(f: ChangeHandler): Checkbox = copy(changeHandler = f)

  /**
    * Show the box as neither on nor off while `m` is true, such as a "select all" box when only
    * some rows are selected. A click still writes true or false to `state`.
    */
  def withMixed(m: Rx[Boolean]): Checkbox = copy(mixed = m)
  def noMixed(): Checkbox                 = withMixed(Rx.const(false))

  /** Mark the box invalid: sets `aria-invalid`, which `uni-ui.css` shows with a red border. */
  def withInvalid(i: Rx[Boolean]): Checkbox  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): Checkbox = copy(disabledState = d)
  def withDisabled(d: Boolean): Checkbox     = withDisabled(Rx.const(d))

  override def render: RxElement = all.label(
    cls          -> "uni-checkbox",
    data("slot") -> "checkbox",
    toggle.rootModifiers,
    input(
      cls          -> "uni-checkbox__box",
      data("slot") -> "checkbox-box",
      toggle.inputModifiers,
      ariaInvalid -> invalid.map(_.toString),
      disabled    -> disabledState
    ),
    span(cls -> "uni-checkbox__label", data("slot") -> "checkbox-label", label)
  )

end Checkbox

/**
  * An on/off switch with its label beside it, bound to `state`, for a setting that applies at once.
  * Use a [[Checkbox]] for a choice that is sent with a form.
  *
  * {{{
  *   Switch(notifications, label = "Notifications")
  * }}}
  *
  * The root is `label.uni-switch`, which holds a native `input.uni-switch__track` with
  * `role="switch"` and `span.uni-switch__label`.
  */
class Switch(
    state: RxVar[Boolean],
    label: DomNode,
    disabledState: Rx[Boolean] = Rx.const(false),
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler
  ): Switch = Switch(state, label, disabledState, changeHandler)

  private val toggle = GatedToggle(
    state,
    Rx.const(false),
    () => changeHandler,
    ToggleWords("switch", "on", "off", "turnOn", "turnOff")
  )

  /** Called before the switch changes; `cancel()` keeps it as it was. Key: `checked`. */
  def onChange(f: ChangeHandler): Switch = copy(changeHandler = f)

  def withDisabled(d: Rx[Boolean]): Switch = copy(disabledState = d)
  def withDisabled(d: Boolean): Switch     = withDisabled(Rx.const(d))

  override def render: RxElement = all.label(
    cls          -> "uni-switch",
    data("slot") -> "switch",
    toggle.rootModifiers,
    input(
      cls          -> "uni-switch__track",
      data("slot") -> "switch-track",
      role         -> "switch",
      toggle.inputModifiers,
      disabled -> disabledState
    ),
    span(cls -> "uni-switch__label", data("slot") -> "switch-label", label)
  )

end Switch
