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
import wvlet.uni.ui.agent.{AgentAction, AgentBinding, AgentRegistry, UiItem}
import wvlet.uni.ui.base.Ids

import scala.language.implicitConversions

/**
  * A few options that are all in view, of which one is chosen, bound to `selected`. Tab moves to
  * the chosen option, and the arrow keys choose the next or previous one. For many options, use
  * [[Select]].
  *
  * {{{
  *   val plan = Rx.variable(Plan.Free)
  *   RadioGroup(plan, options = Plan.values.toSeq, optionLabel = _.toString).withLabel("Plan")
  * }}}
  *
  * To start with nothing chosen, use an `RxVar[Option[A]]` that holds `None`, with `Some` options.
  * `options` can be an `Rx[Seq[A]]`; its values must be distinct. The root is `div.uni-radiogroup`
  * with `role="radiogroup"`, whose options are `label.uni-radio` around a native radio button.
  */
class RadioGroup[A] private (
    selected: RxVar[A],
    options: Rx[Seq[A]],
    optionLabel: A => String,
    label: Option[String],
    isHorizontal: Boolean,
    invalid: Rx[Boolean],
    disabledState: Rx[Boolean],
    changeHandler: ChangeHandler
) extends RxElement:

  // The browser keeps one radio checked, and moves among them with the arrow keys, per name
  private val groupName                    = Ids.next("uni-radiogroup")
  private val rootRef: DomRef[dom.Element] = DomRef[dom.Element]()
  private val lastInput                    = LastInput()
  // The options now shown, in the order of their radio buttons
  private var latest: Seq[A] = Seq.empty

  private def copy(
      label: Option[String] = label,
      isHorizontal: Boolean = isHorizontal,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler
  ): RadioGroup[A] =
    new RadioGroup(
      selected,
      options,
      optionLabel,
      label,
      isHorizontal,
      invalid,
      disabledState,
      changeHandler
    )

  /** The accessible name of the group, for one that is not in a [[Field]]. */
  def withLabel(l: String): RadioGroup[A] = copy(label = Some(l))
  def noLabel(): RadioGroup[A]            = copy(label = None)

  /** Put the options side by side. */
  def horizontal: RadioGroup[A] = copy(isHorizontal = true)

  /** Mark the group invalid: sets `aria-invalid`, which `uni-ui.css` shows with red borders. */
  def withInvalid(i: Rx[Boolean]): RadioGroup[A]  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): RadioGroup[A] = copy(disabledState = d)
  def withDisabled(d: Boolean): RadioGroup[A]     = withDisabled(Rx.const(d))

  /** Called before an option is chosen; `cancel()` keeps the current one. Key: `selected`. */
  def onChange(f: ChangeHandler): RadioGroup[A] = copy(changeHandler = f)

  private def choose(a: A, cause: ChangeCause): Boolean = ChangeGate.write(
    selected,
    "selected",
    a,
    cause,
    changeHandler
  )

  private def onPick(a: A): Unit =
    val reason =
      if lastInput.source == ChangeSource.Keyboard then
        ChangeReason.NavigationKey
      else
        ChangeReason.ItemPress
    if !choose(a, ChangeCause(reason, lastInput.source)) then
      // The browser has already checked and focused the refused option
      rootRef.foreach { root =>
        val radios = root.querySelectorAll("input[type=radio]")
        latest
          .indices
          .foreach { i =>
            radios(i) match
              case AnyRealm.HTMLInputElement(r) =>
                r.checked = latest(i) == selected.get
                if r.checked && root.contains(AnyRealm.activeElementOf(root)) then
                  r.focus()
              case _ =>
          }
      }

  private object agentBinding extends AgentBinding:
    override def kind: String                 = "radiogroup"
    override def namedByText: Boolean         = false
    override def value: Option[String]        = latest.find(_ == selected.get).map(optionLabel)
    override def states: Seq[AnyRef]          = Seq(selected)
    override def changeHandler: ChangeHandler = RadioGroup.this.changeHandler

    // The starting value may be outside the options, such as None, which optionLabel can't name
    override def format(v: Any): String = latest
      .find(_ == v)
      .map(optionLabel)
      .getOrElse(String.valueOf(v))

    private def labels: Seq[String] = AgentBinding.itemLabels(latest.map(optionLabel))

    override def items: Seq[UiItem] = labels.zip(latest).map((l, a) => UiItem(l, a == selected.get))

    override def actions: Seq[AgentAction] = Seq(
      AgentAction.choice("select", "Choose an option", labels)(i =>
        choose(latest(i), AgentAction.cause(ChangeReason.ItemPress))
      )
    )

  end agentBinding

  override def render: RxElement = div(
    rootRef.binding,
    AgentRegistry.attach(agentBinding),
    cls                 -> "uni-radiogroup",
    data("slot")        -> "radiogroup",
    data("orientation") -> (
      if isHorizontal then
        "horizontal"
      else
        "vertical"
    ),
    role -> "radiogroup",
    label.map(l => ariaLabel -> l).getOrElse(DomNode.empty),
    ariaInvalid  -> invalid.map(_.toString),
    ariaDisabled -> disabledState.map(d => Option.when(d)("true")),
    lastInput.modifiers,
    each(
      options.map { xs =>
        latest = xs
        xs
      }
    )(identity) { a =>
      all.label(
        cls          -> "uni-radio",
        data("slot") -> "radio",
        input(
          tpe          -> "radio",
          cls          -> "uni-radio__dot",
          data("slot") -> "radio-dot",
          name         -> groupName,
          checked      -> selected.map(_ == a),
          disabled     -> disabledState,
          EventListenerBinding("change", _ => onPick(a))
        ),
        span(cls -> "uni-radio__label", data("slot") -> "radio-label", optionLabel(a))
      )
    }
  )

end RadioGroup

object RadioGroup:
  // `new` is required in this file: the `apply`s below replace the constructor proxy
  def apply[A](selected: RxVar[A], options: Rx[Seq[A]], optionLabel: A => String): RadioGroup[A] =
    new RadioGroup(
      selected,
      options,
      optionLabel,
      None,
      false,
      Rx.const(false),
      Rx.const(false),
      ChangeGate.noHandler
    )

  def apply[A](selected: RxVar[A], options: Seq[A], optionLabel: A => String): RadioGroup[A] =
    apply(selected, Rx.const(options), optionLabel)
