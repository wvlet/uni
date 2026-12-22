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
import wvlet.uni.rx.{Rx, RxVar}
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentInputError, AgentRegistry}

import scala.language.implicitConversions

/**
  * A handle on a track that sets a number between a minimum and a maximum, bound to `number`. Drag
  * it, click the track, or use the arrow keys, PageUp, PageDown, Home, and End. The range is 0 to
  * 100 in steps of 1 unless [[withRange]] and [[withStep]] set it.
  *
  * {{{
  *   val volume = Rx.variable(50.0)
  *   Slider(volume).withLabel("Volume")
  *   Slider(zoom).withRange(0.5, 2).withStep(0.1).withValueText(z => s"${(z * 100).round}%")
  * }}}
  *
  * `number` changes at every step of a drag; use `Rx.debounce` for work that is too slow for that.
  * One drag is one entry in [[agent.UiHistory]]. It renders a native `input.uni-slider`, with the
  * filled part of the track in `--uni-slider-fill`.
  */
class Slider(
    number: RxVar[Double],
    min: Double = 0,
    max: Double = 100,
    step: Double = 1,
    label: Option[String] = None,
    valueText: Option[Double => String] = None,
    invalid: Rx[Boolean] = Rx.const(false),
    disabledState: Rx[Boolean] = Rx.const(false),
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      min: Double = min,
      max: Double = max,
      step: Double = step,
      label: Option[String] = label,
      valueText: Option[Double => String] = valueText,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler
  ): Slider = Slider(
    number,
    min,
    max,
    step,
    label,
    valueText,
    invalid,
    disabledState,
    changeHandler
  )

  private val lastInput = LastInput()
  // The current pointer drag, so its steps make one history entry
  private var drag: AnyRef = Object()

  /** The lowest and the highest value. */
  def withRange(min: Double, max: Double): Slider = copy(min = min, max = max)

  /** How far one arrow key moves, counted from the minimum. */
  def withStep(s: Double): Slider = copy(step = s)

  /** The accessible name, for a slider that is not in a [[Field]]. */
  def withLabel(l: String): Slider = copy(label = Some(l))
  def noLabel(): Slider            = copy(label = None)

  /** What screen readers and agents read for a value, such as `50%`, instead of the bare number. */
  def withValueText(f: Double => String): Slider = copy(valueText = Some(f))
  def noValueText(): Slider                      = copy(valueText = None)

  /** Mark the slider invalid: sets `aria-invalid`, which `uni-ui.css` shows in red. */
  def withInvalid(i: Rx[Boolean]): Slider  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): Slider = copy(disabledState = d)
  def withDisabled(d: Boolean): Slider     = withDisabled(Rx.const(d))

  /** Called before each step reaches `number`; `cancel()` puts the handle back. Key: `value`. */
  def onChange(f: ChangeHandler): Slider = copy(changeHandler = f)

  private def write(v: Double, cause: ChangeCause): Unit = ChangeGate.write(
    number,
    "value",
    v,
    cause,
    changeHandler
  )

  private def fillPercent(v: Double): Double =
    if max <= min then
      0
    else
      math.max(0.0, math.min(1.0, (v - min) / (max - min))) * 100

  private object agentBinding extends AgentBinding:
    override def kind: String                 = "slider"
    override def value: Option[String]        = Some(format(number.get))
    override def states: Seq[AnyRef]          = Seq(number)
    override def changeHandler: ChangeHandler = Slider.this.changeHandler

    override def format(v: Any): String =
      v match
        case d: Double =>
          valueText.fold(d.toString)(_(d))
        case _ =>
          String.valueOf(v)

    override def actions: Seq[AgentAction] = Seq(
      AgentAction.text("setValue", s"Set a number from ${min} to ${max} in steps of ${step}") { v =>
        val n = v
          .trim
          .toDoubleOption
          .filter(d => d >= min && d <= max)
          .getOrElse(throw AgentInputError(s"'${v}' is not a number from ${min} to ${max}"))
        element match
          case Some(AnyRealm.HTMLInputElement(range)) =>
            // The browser moves the number to the nearest step, as it does for people
            range.value = n.toString
            val stepped = range.value.toDouble
            write(stepped, AgentAction.cause(ChangeReason.Input))
            range.value = number.get.toString
          case _ =>
      }
    )

  end agentBinding

  override def render: RxElement = input(
    tpe          -> "range",
    cls          -> "uni-slider",
    data("slot") -> "slider",
    // Before the value, which the browser fits into the range it knows at that time
    all.min   -> min.toString,
    all.max   -> max.toString,
    all.step  -> step.toString,
    all.value -> number.map(_.toString),
    styleAttr -> number.map(v => s"--uni-slider-fill: ${fillPercent(v)}%"),
    AgentRegistry.attach(agentBinding),
    label.map(l => ariaLabel -> l).getOrElse(DomNode.empty),
    valueText.map(f => ariaValuetext -> number.map(f)).getOrElse(DomNode.empty),
    ariaInvalid -> invalid.map(_.toString),
    disabled    -> disabledState,
    lastInput.modifiers,
    EventListenerBinding("pointerdown", _ => drag = Object()),
    EventListenerBinding(
      "input",
      _.currentTarget match
        case AnyRealm.HTMLInputElement(range) =>
          val v = range.value.toDouble
          if lastInput.source == ChangeSource.Keyboard then
            write(v, ChangeCause(ChangeReason.NavigationKey, ChangeSource.Keyboard))
          else
            ChangeGate.inGesture(drag)(
              write(v, ChangeCause(ChangeReason.Drag, ChangeSource.Pointer))
            )
          // Put back a step that onChange refused
          if range.value.toDouble != number.get then
            range.value = number.get.toString
        case _ =>
    )
  )

end Slider
