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
import wvlet.uni.rx.{Cancelable, OnCompletion, OnError, OnFailure, OnNext, Rx, RxRunner, RxVar}
import wvlet.uni.ui.agent.*
import wvlet.uni.ui.base.*

import scala.collection.mutable
import scala.language.implicitConversions
import scala.scalajs.js
import scala.util.control.NonFatal

/** Where the options of a [[Combobox]] come from. */
private enum ComboboxSource[A]:
  /** A list the browser has, searched there. */
  case Listed(options: Rx[Seq[A]], filter: Option[(String, Seq[A]) => Seq[A]])

  /** A search that returns the options for a text, best first. */
  case Searched(search: String => Rx[Seq[A]])

/** The texts a [[Combobox]] shows under its options. */
private case class ComboboxTexts(
    empty: String = "No matches",
    searching: String = "Searching…",
    failed: Throwable => String = _ => "The search failed. Press Enter to try again",
    more: Int => String = n => s"${n} more. Keep typing to narrow the list"
)

private enum ComboboxStatus:
  case Ready
  case Searching

  /** The list closed before the results came. It keeps its look until it opens again. */
  case Stopped
  case Failed(message: String)

/**
  * What the popup shows.
  *
  * @param more
  *   how many matching options are left out
  */
private case class ComboboxRows[A](hits: Seq[ComboboxHit[A]], more: Int, status: ComboboxStatus)

private case class ComboboxHit[A](option: A, positions: Seq[Int])

/**
  * A text field that searches a list of options and holds the chosen one, bound to `selected`.
  *
  * {{{
  *   val zone = Rx.variable(Option.empty[Zone])
  *   Field("Time zone", Combobox(zone, options = zones, optionLabel = _.name))
  *
  *   // Options from a server
  *   Field("Owner", Combobox.search(owner, optionLabel = _.name)(text => api.findUsers(text)))
  * }}}
  *
  * A click, typing, Up, or Down opens the list. It shows every option, with the chosen one
  * highlighted, until the text is edited, and then the best fuzzy matches. Up and Down move the
  * highlight, and Enter or a click chooses. Escape, or leaving the field, puts the label of the
  * chosen option back; leaving it empty clears the choice.
  *
  * Options must be distinct values. The root is `div.uni-combobox`, which holds
  * `input.uni-combobox__input` (`role="combobox"`). The popup is `div.uni-combobox__popup`, with
  * `role="listbox"` around rows that look like those of [[Select]].
  */
class Combobox[A] private (
    selected: RxVar[Option[A]],
    source: ComboboxSource[A],
    optionLabel: A => String,
    limit: Int,
    texts: ComboboxTexts,
    placeholderText: Option[String],
    label: Option[String],
    invalid: Rx[Boolean],
    disabledState: Rx[Boolean],
    changeHandler: ChangeHandler
) extends RxElement:
  import ComboboxStatus.*

  private def copy(
      source: ComboboxSource[A] = source,
      limit: Int = limit,
      texts: ComboboxTexts = texts,
      placeholderText: Option[String] = placeholderText,
      label: Option[String] = label,
      invalid: Rx[Boolean] = invalid,
      disabledState: Rx[Boolean] = disabledState,
      changeHandler: ChangeHandler = changeHandler
  ): Combobox[A] =
    new Combobox(
      selected,
      source,
      optionLabel,
      limit,
      texts,
      placeholderText,
      label,
      invalid,
      disabledState,
      changeHandler
    )

  /** The accessible name, for a field that is not in a [[Field]]. */
  def withLabel(l: String): Combobox[A] = copy(label = Some(l))
  def noLabel(): Combobox[A]            = copy(label = None)

  /** The text shown while nothing is chosen. */
  def withPlaceholder(p: String): Combobox[A] = copy(placeholderText = Some(p))
  def noPlaceholder(): Combobox[A]            = copy(placeholderText = None)

  /**
    * Replace the fuzzy match: `f` gets the text and every option, and returns the ones to show in
    * order. It isn't called while the text is unedited. [[Combobox.search]] has no filter.
    */
  def withFilter(f: (String, Seq[A]) => Seq[A]): Combobox[A] = withFilterOption(Some(f))
  def noFilter(): Combobox[A]                                = withFilterOption(None)

  private def withFilterOption(f: Option[(String, Seq[A]) => Seq[A]]): Combobox[A] =
    source match
      case ComboboxSource.Listed(options, _) =>
        copy(source = ComboboxSource.Listed(options, f))
      case _ =>
        this

  /** The most options to list at once (100 by default). */
  def withLimit(n: Int): Combobox[A] = copy(limit = math.max(1, n))

  /** The text shown when nothing matches. */
  def withEmptyText(t: String): Combobox[A] = copy(texts = texts.copy(empty = t))

  /** The text shown while [[Combobox.search]] waits for its options. */
  def withSearchingText(t: String): Combobox[A] = copy(texts = texts.copy(searching = t))

  /** The text shown when a search fails; Enter searches again. */
  def withFailedText(f: Throwable => String): Combobox[A] = copy(texts = texts.copy(failed = f))

  /** The text shown when more options match than the list shows, given how many are left out. */
  def withMoreText(f: Int => String): Combobox[A] = copy(texts = texts.copy(more = f))

  /** Mark the field invalid: sets `aria-invalid`, which `uni-ui.css` shows with a red border. */
  def withInvalid(i: Rx[Boolean]): Combobox[A]  = copy(invalid = i)
  def withDisabled(d: Rx[Boolean]): Combobox[A] = copy(disabledState = d)
  def withDisabled(d: Boolean): Combobox[A]     = withDisabled(Rx.const(d))

  /** Called before the choice changes; `cancel()` keeps the current one. Key: `selected`. */
  def onChange(f: ChangeHandler): Combobox[A] = copy(changeHandler = f)

  private val listId    = Ids.next("uni-combobox")
  private val optionIds = mutable.Map.empty[A, String]
  private val rootRef   = DomRef[dom.Element]()
  private val open      = Rx.variable(false)
  private val active    = Rx.variable(Option.empty[A])
  private val rows      = Rx.variable(ComboboxRows[A](Seq.empty, 0, Ready))
  // True while the field holds text a person or an agent changed, not the chosen label
  private var edited = false
  // True when a person changed it: only then does leaving an emptied field clear the choice
  private var typed     = false
  private var composing = false
  private var pressed   = false
  // Every option of a listed source
  private var listed: Seq[A]        = Seq.empty
  private var following: Cancelable = Cancelable.empty
  private var searching: Cancelable = Cancelable.empty
  // The text a server search is running for, without a pause left to wait
  private var running = Option.empty[String]
  // The options of the last finished server search, which an agent can choose after the list closes
  private var found: Seq[A] = Seq.empty
  // The text the rows are for
  private var shownFor = Option.empty[String]

  private object fieldRef extends DomRef[dom.html.Input]:
    override def set(el: dom.html.Input): Unit =
      super.set(el)
      following.cancel
      val choice = selected.subscribe { _ =>
        if !edited then
          showLabel()
      }
      val options =
        source match
          case ComboboxSource.Listed(options, _) =>
            options.subscribe { xs =>
              listed = xs
              if open.get then
                refresh()
            }
          case _ =>
            Cancelable.empty
      following = Cancelable.merge(choice, options)

    override def clear(): Unit =
      super.clear()
      following.cancel
      following = Cancelable.empty
      stopSearch()
      edited = false
      open := false

  end fieldRef

  private def isReady: Boolean = rows.get.status == Ready

  /** Also ends an agent's wait for the results. */
  private def stopSearch(): Unit =
    searching.cancel
    if rows.get.status == Searching then
      rows.update(_.copy(status = Stopped))

  private def showLabel(): Unit = fieldRef.foreach { f =>
    val s = selected.get.fold("")(optionLabel)
    if f.value != s then
      f.value = s
  }

  /** Selects an unedited text, so that typing replaces it. */
  private def selectLabel(): Unit = fieldRef
    .current
    .filter(f => !edited && (AnyRealm.documentOf(f).activeElement eq f))
    .foreach(_.select())

  private def optionId(a: A): String = optionIds.getOrElseUpdate(a, Ids.next(s"${listId}-option"))

  /** The text to search for: empty until the field is edited. */
  private def query: String =
    if edited then
      fieldRef.current.fold("")(_.value.trim)
    else
      ""

  /** Shows `options`, with the chosen one highlighted, or the first match of an edited text. */
  private def show(options: Seq[A], q: String): Unit =
    val shown =
      val first = options.take(limit)
      // The chosen option is in view even when it comes after the limit
      selected.get.filter(a => q.isEmpty && !first.contains(a) && options.contains(a)) match
        case Some(a) =>
          a +: first.dropRight(1)
        case None =>
          first
    val live = shown.toSet
    optionIds.filterInPlace((a, _) => live.contains(a))
    // Options that change under the same text keep the highlight a person moved
    val kept = active.get.filter(a => open.get && shownFor.contains(q) && live.contains(a))
    shownFor = Some(q)
    active :=
      kept.orElse(
        if q.isEmpty then
          selected.get.filter(live.contains)
        else
          shown.headOption
      )
    rows :=
      ComboboxRows(
        shown.map(a =>
          ComboboxHit(a, Fuzzy.matches(q, optionLabel(a)).fold(Seq.empty)(_.positions))
        ),
        options.size - shown.size,
        Ready
      )
    if kept.isEmpty then
      scrollToActive()

  end show

  /** Lists the options for the current text. A server search first waits `delayMillis`. */
  private def refresh(delayMillis: Double = 0): Unit =
    val q = query
    source match
      case ComboboxSource.Listed(_, filter) =>
        show(
          filter match
            case _ if q.isEmpty =>
              listed
            case Some(f) =>
              f(q, listed)
            case None =>
              listed
                .flatMap(a => Fuzzy.matches(q, optionLabel(a)).map(m => (a, m.score)))
                .sortBy(-_._2)
                .map(_._1)
          ,
          q
        )
      case ComboboxSource.Searched(search) =>
        searching.cancel
        running = None
        found = Seq.empty
        // The rows of the last text stay in view, but can't be chosen
        active := None
        rows.update(_.copy(status = Searching))
        if delayMillis > 0 then
          val timer = dom.window.setTimeout(() => run(search, q), delayMillis)
          searching = Cancelable(() => dom.window.clearTimeout(timer))
        else
          run(search, q)

  end refresh

  private def run(search: String => Rx[Seq[A]], q: String): Unit =
    running = Some(q)
    // Cancelling doesn't stop every source, so an answer also checks that it is still wanted
    var wanted                   = true
    var subscription             = Cancelable.empty
    def fail(e: Throwable): Unit =
      if wanted then
        running = None
        active := None
        rows   := ComboboxRows(Seq.empty, 0, Failed(texts.failed(e)))
    def answer(xs: Seq[A]): Unit =
      running = None
      found = xs.take(limit)
      show(xs, q)
    searching = Cancelable { () =>
      wanted = false
      running = None
      subscription.cancel
    }
    try
      subscription =
        RxRunner.run(search(q)) {
          case OnNext(xs) =>
            if wanted then
              answer(xs.asInstanceOf[Seq[A]])
          case OnError(e) =>
            fail(e)
          case OnFailure(e) =>
            fail(e)
          case OnCompletion =>
            if wanted && rows.get.status == Searching then
              answer(Seq.empty)
        }
      if !wanted then
        subscription.cancel
    catch
      case NonFatal(e) =>
        fail(e)

  end run

  private def openList(): Unit =
    if !open.get && !fieldRef.current.exists(_.disabled) then
      refresh()
      open := true
      selectLabel()

  /** Closes the list and puts the chosen label back. The closing list keeps its rows. */
  private def close(): Unit =
    edited = false
    stopSearch()
    open := false
    showLabel()
    selectLabel()

  private def write(a: Option[A], cause: ChangeCause): Unit =
    // Close first, so an onChange handler that moves the focus finds nothing to undo on blur
    edited = false
    stopSearch()
    open := false
    ChangeGate.write(selected, "selected", a, cause, changeHandler)
    showLabel()
    selectLabel()

  private def choose(a: A, cause: ChangeCause): Unit = write(Some(a), cause)

  private def onText(): Unit =
    edited = true
    typed = true
    refresh(Combobox.pauseMillis)
    open := true

  /** The person is done with the field: an emptied field clears the choice. */
  private def leave(): Unit =
    if edited && typed && selected.get.isDefined && fieldRef.current.exists(_.value.isBlank) then
      write(None, ChangeCause(ChangeReason.Input, ChangeSource.Keyboard))
    else
      close()

  private def onPress(): Unit =
    pressed = true
    // A press that ends outside the field has no click: the next press anywhere forgets it
    val forget: js.Function1[dom.Event, Unit] = _ => pressed = false
    fieldRef.foreach(f =>
      AnyRealm
        .windowOf(f)
        .addEventListener(
          "pointerdown",
          forget,
          new dom.EventListenerOptions:
            capture = true
            once = true
        )
    )

  private def onBlur(): Unit =
    // Switching to another window or tab also blurs the field, but keeps it the active element
    val left = fieldRef.current.forall(f => !(AnyRealm.documentOf(f).activeElement eq f))
    if left then
      composing = false
      leave()

  private def moveTo(a: A): Unit =
    active := Some(a)
    scrollToActive()

  private def scrollToActive(): Unit =
    for
      a    <- active.get
      f    <- fieldRef.current
      node <- Option(AnyRealm.documentOf(f).getElementById(optionId(a)))
    do
      node.asInstanceOf[js.Dynamic].scrollIntoView(js.Dynamic.literal(block = "nearest"))

  private def onKey(e: dom.KeyboardEvent): Unit =
    if !composing && !Keyboard.isComposing(e) then
      e.key match
        case "ArrowDown" | "ArrowUp" if !open.get =>
          e.preventDefault()
          openList()
        case "ArrowDown" | "ArrowUp" =>
          e.preventDefault()
          if isReady then
            val options = rows.get.hits.map(_.option)
            RovingFocus
              .nextIndex(
                e.key,
                active.get.fold(-1)(options.indexOf),
                options.size,
                Orientation.Vertical
              )
              .foreach(i => moveTo(options(i)))
        case "Enter" if open.get =>
          e.preventDefault()
          if isReady then
            active.get.foreach(choose(_, ChangeCause.of(ChangeReason.ItemPress, e)))
          else if !running.contains(query) then
            // Search now, without the pause: the rows in view are for another text
            refresh()
        case _ =>

  private def optionRow(hit: ComboboxHit[A]): DomNode =
    val a = hit.option
    div(
      id             -> optionId(a),
      role           -> "option",
      cls            -> "uni-listbox__option",
      data("slot")   -> "combobox-option",
      ariaSelected   -> selected.map(_.contains(a).toString),
      data("active") -> active.map(x => Option.when(x.contains(a))("true")),
      EventListenerBinding(
        "pointermove",
        _ =>
          if isReady then
            active := Some(a)
      ),
      EventListenerBinding(
        "click",
        e =>
          if isReady then
            choose(a, ChangeCause.of(ChangeReason.ItemPress, e))
      ),
      MatchedText(optionLabel(a), hit.positions, "uni-combobox__match")
    )

  private def statusText(r: ComboboxRows[A]): String =
    r.status match
      case Searching | Stopped =>
        texts.searching
      case Failed(message) =>
        message
      case Ready if r.hits.isEmpty =>
        texts.empty
      case Ready if r.more > 0 =>
        texts.more(r.more)
      case Ready =>
        ""

  private def popup(exit: Presence.Exit): RxElement =
    val width = rootRef.current.map(t => s"min-width: ${Rect.of(t).width}px").getOrElse("")
    OverlaySurface(
      exit,
      div(
        cls           -> "uni-listbox uni-combobox__popup",
        data("slot")  -> "combobox-popup",
        data("state") -> "open",
        styleAttr     -> width,
        // Keep the focus in the field
        EventListenerBinding("mousedown", e => e.preventDefault()),
        div(
          id           -> listId,
          role         -> "listbox",
          data("slot") -> "combobox-list",
          ariaLabel    -> fieldRef.current.fold("")(AgentDom.labelOf(_)),
          ariaBusy     ->
            rows.map(r => Option.when(r.status == Searching || r.status == Stopped)("true")),
          each(rows.map(_.hits))(_.option)(optionRow)
        ),
        div(
          cls          -> "uni-combobox__status",
          data("slot") -> "combobox-status",
          role         -> "status",
          rows.map(statusText)
        )
      ),
      anchor = () => rootRef.current.map(Rect.of),
      inside = el => el +: rootRef.current.toSeq,
      side = Side.Bottom,
      align = Align.Start,
      offset = 4,
      modal = false,
      dismissOnOutside = true,
      onDismiss =
        () =>
          // A press outside comes before the blur it causes
          if ChangeCause.current.reason == ChangeReason.EscapeKey then
            close()
          else
            leave()
      ,
      // The focus stays in the field; aria-activedescendant names the highlighted option
      initialFocus =
        _ =>
          scrollToActive()
          None
      ,
      returnFocus = false
    )

  end popup

  /**
    * Agents search as a person does: the text goes into the field and the list opens. A snapshot
    * lists only so many items, so `search` is how an agent finds an option in a long list.
    */
  private object agentBinding extends AgentBinding:
    override def kind: String                 = "combobox"
    override def value: Option[String]        = Some(format(selected.get))
    override def states: Seq[AnyRef]          = Seq(selected)
    override def changeHandler: ChangeHandler = Combobox.this.changeHandler
    override def format(v: Any): String       = v.asInstanceOf[Option[A]].fold("")(optionLabel)

    private def isListed: Boolean =
      source match
        case ComboboxSource.Listed(_, _) =>
          true
        case _ =>
          false

    // The options an agent can choose now
    private def choices: Seq[A] =
      if isListed then
        listed
      else
        found

    override def items: Seq[UiItem] =
      val all    = choices
      val labels = all.zip(AgentBinding.itemLabels(all.map(optionLabel)))
      val shown  =
        if open.get && isListed then
          val byOption = labels.toMap
          rows.get.hits.flatMap(h => byOption.get(h.option).map(h.option -> _))
        else
          labels
      shown.map((a, l) => UiItem(l, selected.get.contains(a)))

    override def actions: Seq[AgentAction] =
      val search = AgentAction
        .text("search", "Type a text to list the matching options in items")(t =>
          fieldRef.foreach { f =>
            f.value = t
            edited = true
            typed = false
            refresh()
            open := true
          }
        )
        .withResult { () =>
          rows
            .filter(_.status != Searching)
            .take(1)
            .map(
              _.status match
                case Failed(message) =>
                  Some(message)
                case Stopped =>
                  Some("The list closed before the search finished")
                case _ =>
                  None
            )
        }
      val all    = choices
      val select =
        AgentAction.choice(
          "select",
          "Choose an option",
          AgentBinding.itemLabels(all.map(optionLabel))
        )(i => choose(all(i), AgentAction.cause(ChangeReason.ItemPress)))
      val clear =
        Option.when(selected.get.isDefined)(
          AgentAction("clear", "Choose nothing")(() =>
            write(None, AgentAction.cause(ChangeReason.Input))
          )
        )
      Seq(search) ++ Option.when(all.nonEmpty)(select) ++ clear

    end actions

  end agentBinding

  override def render: RxElement = div(
    rootRef.binding,
    cls           -> "uni-combobox",
    data("slot")  -> "combobox",
    data("state") -> open.map(Popover.stateName),
    input(
      tpe              -> "text",
      cls              -> "uni-input uni-combobox__input",
      data("slot")     -> "combobox-input",
      role             -> "combobox",
      autocomplete     -> "off",
      ariaAutocomplete -> "list",
      ariaHaspopup     -> "listbox",
      ariaExpanded     -> open.map(_.toString),
      // Only while open: a closed popup is not in the document, and the reference would dangle
      ariaControls         -> open.map(o => Option.when(o)(listId)),
      ariaActivedescendant -> open.join(active).map((o, a) => a.filter(_ => o).map(optionId)),
      placeholderText.map(p => placeholder -> p).getOrElse(DomNode.empty),
      label.map(l => ariaLabel -> l).getOrElse(DomNode.empty),
      ariaInvalid -> invalid.map(_.toString),
      disabled    -> disabledState,
      fieldRef.binding,
      AgentRegistry.attach(agentBinding),
      // A click on the Field's label also clicks the input, but doesn't press it
      EventListenerBinding("pointerdown", _ => onPress()),
      EventListenerBinding(
        "click",
        _ =>
          if pressed && !open.get then
            openList()
          pressed = false
      ),
      EventListenerBinding("compositionstart", _ => composing = true),
      EventListenerBinding(
        "compositionend",
        _ =>
          composing = false
          onText()
      ),
      EventListenerBinding(
        "input",
        _ =>
          if !composing then
            onText()
          else
            edited = true
            typed = true
      ),
      EventListenerBinding("focus", _ => selectLabel()),
      EventListenerBinding("blur", _ => onBlur()),
      EventListenerBinding("keydown", e => onKey(e.asInstanceOf[dom.KeyboardEvent]))
    ),
    span(cls -> "uni-combobox__chevron", data("slot") -> "combobox-chevron", ariaHidden -> "true"),
    Presence(open)(exit => OverlaySurface.portal(rootRef)(popup(exit)))
  )

end Combobox

object Combobox:
  // A pause in typing this long starts a server search
  private val pauseMillis = 200.0

  // `new` is required in this file: the `apply`s below replace the constructor proxy
  def apply[A](
      selected: RxVar[Option[A]],
      options: Rx[Seq[A]],
      optionLabel: A => String
  ): Combobox[A] = of(selected, ComboboxSource.Listed(options, None), optionLabel)

  def apply[A](selected: RxVar[Option[A]], options: Seq[A], optionLabel: A => String): Combobox[A] =
    apply(selected, Rx.const(options), optionLabel)

  /**
    * Options from a search, such as on a server. `options` gets the text, which is empty when the
    * list opens, and returns the options in the order to show. It runs after a short pause in
    * typing, and the answer to an old text is dropped.
    */
  def search[A](selected: RxVar[Option[A]], optionLabel: A => String)(
      options: String => Rx[Seq[A]]
  ): Combobox[A] = of(selected, ComboboxSource.Searched(options), optionLabel)

  private def of[A](
      selected: RxVar[Option[A]],
      source: ComboboxSource[A],
      optionLabel: A => String
  ): Combobox[A] =
    new Combobox(
      selected,
      source,
      optionLabel,
      limit = 100,
      texts = ComboboxTexts(),
      placeholderText = None,
      label = None,
      invalid = Rx.const(false),
      disabledState = Rx.const(false),
      changeHandler = ChangeGate.noHandler
    )

end Combobox
