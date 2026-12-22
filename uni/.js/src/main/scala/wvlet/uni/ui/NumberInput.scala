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
import wvlet.uni.dom.{AnyRealm, Keyboard}
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentInputError, AgentRegistry}
import wvlet.uni.ui.base.{Ids, NumberText}

import scala.language.implicitConversions

/** The number a [[NumberInput]] is bound to, which may be allowed to be empty. */
private trait NumberState:
  def target: AnyRef
  def get: Option[Double]
  def rx: Rx[Option[Double]]
  def canBeEmpty: Boolean
  def write(v: Option[Double], cause: ChangeCause, handler: ChangeHandler): Unit

  /** The number in a value that `onChange` or the history got. */
  def number(v: Any): Option[Double] =
    v match
      case d: Double =>
        Some(d)
      case Some(d: Double) =>
        Some(d)
      case _ =>
        None

private class RequiredNumber(state: RxVar[Double]) extends NumberState:
  override def target: AnyRef         = state
  override def get: Option[Double]    = Some(state.get)
  override def rx: Rx[Option[Double]] = state.map(Some(_))
  override def canBeEmpty: Boolean    = false
  override def write(v: Option[Double], cause: ChangeCause, handler: ChangeHandler): Unit = v
    .foreach(ChangeGate.write(state, "value", _, cause, handler))

private class OptionalNumber(state: RxVar[Option[Double]]) extends NumberState:
  override def target: AnyRef         = state
  override def get: Option[Double]    = state.get
  override def rx: Rx[Option[Double]] = state
  override def canBeEmpty: Boolean    = true
  override def write(v: Option[Double], cause: ChangeCause, handler: ChangeHandler): Unit =
    ChangeGate.write(state, "value", v, cause, handler)

/**
  * A field for an exact number, with buttons that step it, bound to `number`.
  *
  * {{{
  *   val replicas = Rx.variable(3.0)
  *   Field("Replicas", NumberInput(replicas).withRange(1, 20))
  *
  *   // An empty field means None
  *   val limit = Rx.variable(Option.empty[Double])
  *   Field("Memory limit", NumberInput.optional(limit).withMin(0).withUnit("GB"))
  * }}}
  *
  * `number` changes on Enter, when focus leaves the field, or on a step, not on every key. A typed
  * number outside the range moves to the nearest limit, and text that isn't a number goes back to
  * the last one. Up and Down step the number, Shift with them and PageUp and PageDown move ten
  * steps, and Home and End go to the limits, when there are any. Holding a button or an arrow key
  * repeats, as one entry in [[agent.UiHistory]].
  *
  * The field reads and shows the number in the browser's language. The root is `div.uni-number`,
  * which holds `input.uni-number__input` (`role="spinbutton"`) and two `button.uni-number__step`.
  */
class NumberInput private (
    state: NumberState,
    min: Option[Double],
    max: Option[Double],
    step: Double,
    decimals: Option[Int],
    unit: Option[String],
    placeholderText: Option[String],
    label: Option[String],
    invalid: Rx[Boolean],
    disabledState: Rx[Boolean],
    changeHandler: ChangeHandler,
    text: NumberText
) extends RxElement:
  private def copy(
      min: Option[Double] = min,
      max: Option[Double] = max,
      step: Double = step,
      decimals: Option[Int] = decimals,
      unit: Option[String] = unit,
      placeholderText: Option[String] = placeholderText,
      label: Option[String] = label,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler,
      text: NumberText = text
  ): NumberInput =
    new NumberInput(
      state,
      min,
      max,
      step,
      decimals,
      unit,
      placeholderText,
      label,
      invalid,
      disabledState,
      changeHandler,
      text
    )

  /** The lowest and the highest number. */
  def withRange(min: Double, max: Double): NumberInput = copy(min = Some(min), max = Some(max))
  def noRange(): NumberInput                           = copy(min = None, max = None)

  /** The lowest number, with no highest one unless [[withMax]] or [[withRange]] sets it. */
  def withMin(m: Double): NumberInput = copy(min = Some(m))
  def withMax(m: Double): NumberInput = copy(max = Some(m))

  /** How far a button or an arrow key moves. A typed number doesn't have to be on a step. */
  def withStep(s: Double): NumberInput = copy(step = s)

  /** Show exactly this many decimals, and round typed numbers to them. */
  def withDecimals(n: Int): NumberInput = copy(decimals = Some(math.max(0, math.min(20, n))))
  def noDecimals(): NumberInput         = copy(decimals = None)

  /** Text shown after the number, such as `GB`. */
  def withUnit(u: String): NumberInput = copy(unit = Some(u))
  def noUnit(): NumberInput            = copy(unit = None)

  /** The text shown while the field is empty. */
  def withPlaceholder(p: String): NumberInput = copy(placeholderText = Some(p))
  def noPlaceholder(): NumberInput            = copy(placeholderText = None)

  /** The accessible name, for a field that is not in a [[Field]]. */
  def withLabel(l: String): NumberInput = copy(label = Some(l))
  def noLabel(): NumberInput            = copy(label = None)

  /** Mark the field invalid: sets `aria-invalid`, which `uni-ui.css` shows with a red border. */
  def withInvalid(i: Rx[Boolean]): NumberInput  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): NumberInput = copy(disabledState = d)
  def withDisabled(d: Boolean): NumberInput     = withDisabled(Rx.const(d))

  /** Called before a new number is written; `cancel()` puts the old one back. Key: `value`. */
  def onChange(f: ChangeHandler): NumberInput = copy(changeHandler = f)

  /** Read and show numbers as in `language`, such as `de`, not in the browser's language. */
  def withLanguage(language: String): NumberInput = copy(text = NumberText.of(language))

  private val inputId = Ids.next("uni-number")
  // True while the field holds typed text that is not in `state` yet
  private var edited                = false
  private var following: Cancelable = Cancelable.empty
  // The key or button being held, so its steps make one history entry
  private var hold: AnyRef  = Object()
  private var stopRepeating = Cancelable.empty

  private object fieldRef extends DomRef[dom.html.Input]:
    override def set(el: dom.html.Input): Unit =
      super.set(el)
      following.cancel
      // An app write, or an undo, also replaces text that is being typed
      following = state.rx.subscribe(_ => show())

    override def clear(): Unit =
      super.clear()
      following.cancel
      following = Cancelable.empty
      stopRepeating.cancel

  private def format(v: Option[Double]): String = v.fold("")(text.format(_, decimals))

  private def show(): Unit =
    edited = false
    fieldRef.foreach { f =>
      val s = format(state.get)
      if f.value != s then
        f.value = s
    }

  private def clamp(v: Double): Double =
    val low = max.fold(v)(math.min(v, _))
    min.fold(low)(math.max(low, _))

  private def typed: Option[Double] = fieldRef.current.flatMap(f => text.parse(f.value))

  private def write(v: Option[Double], cause: ChangeCause): Unit =
    // First, so an onChange handler that moves the focus doesn't commit the old text on blur
    edited = false
    state.write(v, cause, changeHandler)
    show()

  /** Takes over the typed text, if any. */
  private def commit(): Unit =
    if edited then
      val cause = ChangeCause(ChangeReason.Input, ChangeSource.Keyboard)
      typed match
        case Some(v) =>
          write(Some(clamp(decimals.fold(v)(NumberText.round(v, _)))), cause)
        case None if state.canBeEmpty && fieldRef.current.exists(_.value.isBlank) =>
          write(None, cause)
        case None =>
          show()

  private def stepBy(steps: Int, cause: ChangeCause): Unit =
    // Goes on from text that is still being typed, and from 0 in an empty field
    val from =
      if edited then
        typed.orElse(state.get)
      else
        state.get
    val to = clamp(NumberText.add(from.getOrElse(0.0), NumberText.times(step, steps)))
    ChangeGate.inGesture(hold)(write(Some(to), cause))

  private def onKey(e: dom.KeyboardEvent): Unit =
    if !Keyboard.isComposing(e) && !e.ctrlKey && !e.metaKey && !e.altKey then
      val cause                = ChangeCause(ChangeReason.NavigationKey, ChangeSource.Keyboard)
      def navigate(f: => Unit) =
        e.preventDefault()
        if !e.repeat then
          hold = Object()
        f
      val many =
        if e.shiftKey then
          10
        else
          1
      e.key match
        case "Enter" =>
          commit()
        case "ArrowUp" =>
          navigate(stepBy(many, cause))
        case "ArrowDown" =>
          navigate(stepBy(-many, cause))
        case "PageUp" =>
          navigate(stepBy(10, cause))
        case "PageDown" =>
          navigate(stepBy(-10, cause))
        case "Home" if min.isDefined && !e.shiftKey =>
          navigate(write(min, cause))
        case "End" if max.isDefined && !e.shiftKey =>
          navigate(write(max, cause))
        case _ =>

  // Steps once, then again and again until the pointer is released anywhere in the window
  private def startRepeating(button: dom.html.Button, steps: Int): Unit =
    stopRepeating.cancel
    hold = Object()
    val cause                      = ChangeCause(ChangeReason.Press, ChangeSource.Pointer)
    val win                        = AnyRealm.windowOf(button)
    var timer                      = 0
    def again(delay: Double): Unit =
      timer = win.setTimeout(
        () =>
          if button.disabled then
            stopRepeating.cancel
          else
            stepBy(steps, cause)
            again(NumberInput.repeatMillis)
        ,
        delay
      )
    val stop: scala.scalajs.js.Function1[dom.Event, Unit] = _ => stopRepeating.cancel
    val ends = Seq("pointerup", "pointercancel", "blur")
    ends.foreach(win.addEventListener(_, stop))
    stopRepeating = Cancelable { () =>
      win.clearTimeout(timer)
      ends.foreach(win.removeEventListener(_, stop))
    }
    stepBy(steps, cause)
    again(NumberInput.holdMillis)

  end startRepeating

  private def stepButton(name: String, slot: String, sign: String, steps: Int): RxElement =
    val limit =
      if steps > 0 then
        max
      else
        min
    val atLimit = state
      .rx
      .map(v =>
        limit.exists(l =>
          v.exists(x =>
            if steps > 0 then
              x >= l
            else
              x <= l
          )
        )
      )
    button(
      tpe -> "button",
      cls -> "uni-number__step",
      // The arrow keys do the same, so Tab goes from the field to the next control
      tabindex     -> "-1",
      data("slot") -> slot,
      ariaLabel    -> name,
      ariaControls -> inputId,
      disabled     -> disabledState.join(atLimit).map((d, l) => d || l),
      // Keep the focus where it is
      EventListenerBinding("mousedown", e => e.preventDefault()),
      EventListenerBinding(
        "pointerdown",
        e =>
          e.currentTarget match
            case AnyRealm.HTMLButtonElement(b)
                if !b.disabled && e.asInstanceOf[dom.PointerEvent].button == 0 =>
              startRepeating(b, steps)
            case _ =>
      ),
      // A press by a screen reader or by code has no pointer events
      EventListenerBinding(
        "click",
        e =>
          if ChangeSource.of(e) != ChangeSource.Pointer then
            hold = Object()
            stepBy(steps, ChangeCause.of(ChangeReason.Press, e))
      ),
      span(ariaHidden -> "true", sign)
    )

  end stepButton

  private object agentBinding extends AgentBinding:
    override def kind: String                 = "numberinput"
    override def value: Option[String]        = Some(format(state.get))
    override def states: Seq[AnyRef]          = Seq(state.target)
    override def changeHandler: ChangeHandler = NumberInput.this.changeHandler
    // Agents read and write plain numbers, whatever the browser's language is
    override def format(v: Any): String =
      state.number(v).fold("")(NumberInput.plain.format(_, decimals))

    private def range: String =
      (min, max) match
        case (Some(a), Some(b)) =>
          s" from ${a} to ${b}"
        case (Some(a), None) =>
          s" of at least ${a}"
        case (None, Some(b)) =>
          s" of at most ${b}"
        case _ =>
          ""

    override def actions: Seq[AgentAction] =
      val set =
        AgentAction.text("setValue", s"Set a number${range}, such as 1499.5") { v =>
          val n = v
            .trim
            .toDoubleOption
            .filter(d => !d.isNaN && !d.isInfinity)
            .map(d => decimals.fold(d)(NumberText.round(d, _)))
            .filter(d => clamp(d) == d)
            .getOrElse(throw AgentInputError(s"'${v}' is not a number${range}"))
          write(Some(n), AgentAction.cause(ChangeReason.Input))
        }
      val clear =
        Option.when(state.canBeEmpty && state.get.isDefined)(
          AgentAction("clear", "Empty the field")(() =>
            write(None, AgentAction.cause(ChangeReason.Input))
          )
        )
      set +: clear.toSeq

  end agentBinding

  override def render: RxElement = div(
    cls          -> "uni-number",
    data("slot") -> "number-input",
    input(
      id           -> inputId,
      tpe          -> "text",
      cls          -> "uni-number__input",
      data("slot") -> "number-input-field",
      role         -> "spinbutton",
      autocomplete -> "off",
      // The number keyboard of an iPhone has no minus key
      inputmode -> (
        if !min.exists(_ >= 0) then
          "text"
        else if decimals.contains(0) then
          "numeric"
        else
          "decimal"
      ),
      min.map(m => ariaValuemin -> m.toString).getOrElse(DomNode.empty),
      max.map(m => ariaValuemax -> m.toString).getOrElse(DomNode.empty),
      ariaValuenow  -> state.rx.map(_.map(_.toString)),
      ariaValuetext -> state.rx.map(_.map(v => (format(Some(v)) +: unit.toSeq).mkString(" "))),
      placeholderText.map(p => placeholder -> p).getOrElse(DomNode.empty),
      label.map(l => ariaLabel -> l).getOrElse(DomNode.empty),
      ariaInvalid -> invalid.map(_.toString),
      disabled    -> disabledState,
      fieldRef.binding,
      AgentRegistry.attach(agentBinding),
      EventListenerBinding("input", _ => edited = true),
      EventListenerBinding("blur", _ => commit()),
      EventListenerBinding("keydown", e => onKey(e.asInstanceOf[dom.KeyboardEvent]))
    ),
    unit
      .map(u =>
        span(
          cls          -> "uni-number__unit",
          data("slot") -> "number-input-unit",
          ariaHidden   -> "true",
          u
        )
      )
      .getOrElse(DomNode.empty),
    stepButton("Decrease", "number-input-decrease", "−", -1),
    stepButton("Increase", "number-input-increase", "+", 1)
  )

end NumberInput

object NumberInput:
  private val holdMillis   = 400.0
  private val repeatMillis = 60.0
  private val plain        = NumberText('.', ',')

  // `new` is required in this file: the `apply` below replaces the constructor proxy
  def apply(number: RxVar[Double]): NumberInput = of(RequiredNumber(number))

  /** A field that can be empty, which means `None`. */
  def optional(number: RxVar[Option[Double]]): NumberInput = of(OptionalNumber(number))

  private def of(state: NumberState): NumberInput =
    new NumberInput(
      state,
      min = None,
      max = None,
      step = 1,
      decimals = None,
      unit = None,
      placeholderText = None,
      label = None,
      invalid = Rx.const(false),
      disabledState = Rx.const(false),
      changeHandler = ChangeGate.noHandler,
      text = NumberText.browser
    )

end NumberInput
