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
import wvlet.uni.dom.HtmlTags
import wvlet.uni.dom.Keyboard
import wvlet.uni.dom.all.*
import wvlet.uni.dom.all.given
import wvlet.uni.rx.{Cancelable, Rx, RxVar}
import wvlet.uni.text.markdown.Markdown
import wvlet.uni.ui.base.{Anchored, Rect, Side}
import wvlet.uni.text.syntax.{
  CompletionItem,
  HoverInfo,
  Language,
  LanguageSupport,
  LineState,
  SyntaxHighlighter,
  TextRange,
  Token,
  TokenKind
}

import scala.collection.mutable.ArrayBuffer
import scala.language.implicitConversions
import scala.scalajs.js

/**
  * A marker in the editor's gutter, such as an error or a result for a line
  *
  * @param line
  *   the 1-origin line. While people edit, a marker moves with its line until the app sets new
  *   markers.
  * @param kind
  *   names the CSS modifier `uni-code-marker--<kind>`; `error`, `warning`, `info`, and `success`
  *   have built-in colors
  * @param message
  *   shown while the pointer is over the marker
  * @param clickable
  *   shows a pointer cursor, for markers handled by [[CodeEditor.onMarkerClick]]
  */
case class LineMarker(line: Int, kind: String, message: String = "", clickable: Boolean = false)

/**
  * A cursor position, 1-origin like an editor's status bar
  */
case class TextPosition(line: Int, column: Int)

/**
  * A code editor bound to `text`, with syntax coloring, a gutter of line numbers and markers, key
  * bindings, and the editing helpers of a code editor: closing brackets and quotes, keeping the
  * indent on Enter, Tab to indent, Mod-/ to comment lines out, and Alt-Up/Down to move lines
  * (Shift-Alt-Up/Down to copy them). While focused, it highlights the cursor line and the bracket
  * matching the one at the cursor. Mod-F opens a find bar, and Alt-Mod-F (Ctrl-H outside macOS)
  * adds its replace row. Esc and then Tab moves focus out of the editor.
  *
  * {{{
  *   val query = Rx.variable("select * from orders")
  *   CodeEditor(query)
  *     .withLanguage(Language.sql)
  *     .withLineNumbers()
  *     .withKeyBinding("Mod-Enter", () => run(query.get))
  * }}}
  *
  * The text is a plain `<textarea>`, so typing, IME input, selection, undo, and screen readers work
  * as in any text field; the colors are drawn on a layer behind it.
  *
  * Completion and hover come from the language's [[wvlet.uni.text.syntax.LanguageSupport]]: the
  * completion list opens on its trigger characters, Ctrl-Space, or Alt-Esc, and a hover card shows
  * Markdown docs for the text under the pointer.
  */
class CodeEditor(
    text: RxVar[String],
    language: Rx[Language] = Rx.const(Language.plainText),
    lineNumbers: Boolean = false,
    wordWrap: Boolean = false,
    autoHeight: Option[(Int, Int)] = None,
    indentUnit: String = "  ",
    label: Option[String] = None,
    placeholderText: Option[String] = None,
    readOnlyState: Rx[Boolean] = Rx.const(false),
    markers: Rx[Seq[LineMarker]] = Rx.const(Seq.empty),
    keyBindings: Seq[(KeyBinding, () => Unit)] = Seq.empty,
    markerClickHandler: Option[Int => Unit] = None,
    focusHandler: Option[() => Unit] = None,
    changeHandler: ChangeHandler = ChangeGate.noHandler
) extends RxElement:
  private def copy(
      language: Rx[Language] = language,
      lineNumbers: Boolean = lineNumbers,
      wordWrap: Boolean = wordWrap,
      autoHeight: Option[(Int, Int)] = autoHeight,
      indentUnit: String = indentUnit,
      label: Option[String] = label,
      placeholderText: Option[String] = placeholderText,
      readOnlyState: Rx[Boolean] = readOnlyState,
      markers: Rx[Seq[LineMarker]] = markers,
      keyBindings: Seq[(KeyBinding, () => Unit)] = keyBindings,
      markerClickHandler: Option[Int => Unit] = markerClickHandler,
      focusHandler: Option[() => Unit] = focusHandler,
      changeHandler: ChangeHandler = changeHandler
  ): CodeEditor = CodeEditor(
    text,
    language,
    lineNumbers,
    wordWrap,
    autoHeight,
    indentUnit,
    label,
    placeholderText,
    readOnlyState,
    markers,
    keyBindings,
    markerClickHandler,
    focusHandler,
    changeHandler
  )

  def withLanguage(l: Rx[Language]): CodeEditor = copy(language = l)
  def withLanguage(l: Language): CodeEditor     = withLanguage(Rx.const(l))

  def withLineNumbers(): CodeEditor = copy(lineNumbers = true)
  def noLineNumbers(): CodeEditor   = copy(lineNumbers = false)

  /** Wrap long lines at the editor's width instead of scrolling sideways */
  def withWordWrap(): CodeEditor = copy(wordWrap = true)
  def noWordWrap(): CodeEditor   = copy(wordWrap = false)

  /**
    * Size the editor to its text, between `min` and `max` pixels, as for notebook cells. Without it
    * the editor fills its container's height.
    */
  def withAutoHeight(min: Int, max: Int): CodeEditor = copy(autoHeight = Some((min, max)))
  def noAutoHeight(): CodeEditor                     = copy(autoHeight = None)

  /** The text Tab inserts, two spaces by default */
  def withIndentUnit(unit: String): CodeEditor = copy(indentUnit = unit)

  def withLabel(l: String): CodeEditor = copy(label = Some(l))
  def noLabel(): CodeEditor            = copy(label = None)

  def withPlaceholder(p: String): CodeEditor = copy(placeholderText = Some(p))
  def noPlaceholder(): CodeEditor            = copy(placeholderText = None)

  def withReadOnly(r: Rx[Boolean]): CodeEditor = copy(readOnlyState = r)
  def withReadOnly(r: Boolean): CodeEditor     = withReadOnly(Rx.const(r))

  def withMarkers(m: Rx[Seq[LineMarker]]): CodeEditor = copy(markers = m)

  /**
    * Run `action` on a key, such as `Mod-Enter` or the chord `Ctrl-J Ctrl-R`; see [[KeyBinding]].
    * Bindings work in read-only editors too.
    */
  def withKeyBinding(keys: String, action: () => Unit): CodeEditor = copy(keyBindings =
    keyBindings :+ (KeyBinding.parse(keys) -> action)
  )

  /** Called with the index, in the current markers, of a clicked clickable marker */
  def onMarkerClick(f: Int => Unit): CodeEditor = copy(markerClickHandler = Some(f))

  def onFocus(f: () => Unit): CodeEditor = copy(focusHandler = Some(f))

  /** Called before typed text reaches `text`; `cancel()` puts the editor back. Key: `value`. */
  def onChange(f: ChangeHandler): CodeEditor = copy(changeHandler = f)

  private val field = GatedText(text, () => changeHandler)

  // Mounted DOM and the per-line state drawn from it
  private var root: dom.HTMLElement            = null
  private var input: dom.html.TextArea         = null
  private var overlay: dom.HTMLElement         = null
  private var decorations: dom.HTMLElement     = null
  private var currentLineEl: dom.HTMLElement   = null
  private var bracketEls: Seq[dom.HTMLElement] = Seq.empty
  private var gutterInner: dom.HTMLElement     = null
  private val gutterRowEls                     = ArrayBuffer.empty[dom.HTMLElement]
  private val markerEls                        = ArrayBuffer.empty[dom.Element]
  private var gutter: dom.HTMLElement          = null
  private var hoverCard: dom.HTMLElement       = null
  private var completionEl: dom.HTMLElement    = null
  private var docCard: dom.HTMLElement         = null
  private val lines                            = ArrayBuffer.empty[String]
  private val lineTokens                       = ArrayBuffer.empty[IndexedSeq[Token]]
  private val startStates                      = ArrayBuffer(LineState.initial)
  private val lineEls                          = ArrayBuffer.empty[dom.HTMLElement]
  private var currentLanguage: Language        = Language.plainText
  private var markerLines: ArrayBuffer[Int]    = ArrayBuffer.empty
  private var currentMarkers: Seq[LineMarker]  = Seq.empty
  private var showMarkerColumn                 = false
  private var escaped                          = false
  private var lastSynced: String               = null
  // The text the current markers were set for; markers set for the new text need no shift
  private var markersText: String = null
  private val describedId         = nextDescribedId()
  private val completionId        = s"${describedId}-completion"
  // The completion session: open from `completionStart` (the word start) until it closes
  private var completionOpen                       = false
  private var completionStart                      = 0
  private var completionItems: Seq[CompletionItem] = Seq.empty
  private var shownItems: Seq[CompletionItem]      = Seq.empty
  private var activeItem                           = 0
  private var completionRequest: Cancelable        = Cancelable.empty
  private var inserting                            = false
  // Hover: the pending timer, the request, and the range the open card describes
  private var hoverTimer: Int                = -1
  private var hideTimer: Int                 = -1
  private var hoverRequest: Cancelable       = Cancelable.empty
  private var hoverRange: Option[TextRange]  = None
  private var shownWord: String              = null
  private var completionAnchor: Option[Rect] = None
  private var subscriptions                  = List.empty[Cancelable]
  private val cleanups                       = ArrayBuffer.empty[() => Unit]
  private lazy val keys                      = KeyMatcher(keyBindings, macPlatform)

  // The find bar, made on first use
  private var find: CodeFind = null
  // Selections to restore when the browser undoes or redoes a helper's change
  private val undoCaret = UndoCaret()

  override def beforeRender: Unit = field.mount()

  override def beforeUnmount: Unit =
    field.unmount()
    subscriptions.foreach(_.cancel)
    subscriptions = Nil
    cleanups.foreach(_())
    cleanups.clear()
    closeCompletion()
    hideDocs()
    Seq(hoverCard, completionEl, docCard).foreach(el =>
      if el != null && el.parentNode != null then
        el.parentNode.removeChild(el)
    )
    hoverCard = null
    completionEl = null
    docCard = null
    root = null
    input = null
    find = null

  override def render: RxElement = div(
    cls          -> "uni-code-editor",
    data("wrap") -> wordWrap.toString,
    autoHeight.map(_ => data("auto-height") -> "true").getOrElse(DomNode.empty),
    div(cls -> "uni-code-gutter", ariaHidden -> "true"),
    div(
      cls -> "uni-code-body",
      // Under the colored text: the cursor line and matching brackets, scrolled with the overlay
      div(
        cls        -> "uni-code-decorations",
        ariaHidden -> "true",
        div(cls -> "uni-code-current-line"),
        div(cls -> "uni-code-bracket-match"),
        div(cls -> "uni-code-bracket-match")
      ),
      div(cls -> "uni-code-overlay", ariaHidden -> "true"),
      textarea(
        cls                          -> "uni-code-input",
        data("slot")                 -> "code-editor",
        spellcheck                   -> "false",
        autocomplete                 -> "off",
        autocapitalize               -> "off",
        HtmlTags.attr("autocorrect") -> "off",
        wrap                         -> (
          if wordWrap then
            "soft"
          else
            "off"
        ),
        HtmlTags.attr("aria-describedby") -> describedId,
        field.modifiers,
        fieldModifiers(placeholderText, label, Rx.const(false), Rx.const(false), readOnlyState)
      )
    ),
    // The marker message of the cursor line, read by screen readers with the text field
    span(cls -> "uni-code-sr", id           -> describedId),
    div(cls  -> "uni-code-hover", role      -> "tooltip"),
    div(cls  -> "uni-code-completion", id   -> completionId, role -> "listbox"),
    div(cls  -> "uni-code-hover-card", role -> "tooltip")
  )

  override def onMount(node: Any): Unit =
    node match
      case AnyRealm.HTMLElement(el) =>
        root = el
        input = el.querySelector(".uni-code-input").asInstanceOf[dom.html.TextArea]
        overlay = el.querySelector(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
        decorations = el.querySelector(".uni-code-decorations").asInstanceOf[dom.HTMLElement]
        currentLineEl = el.querySelector(".uni-code-current-line").asInstanceOf[dom.HTMLElement]
        val brackets = el.querySelectorAll(".uni-code-bracket-match")
        bracketEls = (0 until brackets.length).map(brackets(_).asInstanceOf[dom.HTMLElement])
        gutter = el.querySelector(".uni-code-gutter").asInstanceOf[dom.HTMLElement]
        hoverCard = el.querySelector(".uni-code-hover").asInstanceOf[dom.HTMLElement]
        completionEl = el.querySelector(".uni-code-completion").asInstanceOf[dom.HTMLElement]
        docCard = el.querySelector(".uni-code-hover-card").asInstanceOf[dom.HTMLElement]
        // At the end of <body>, like other uni-ui overlays, so no ancestor's overflow clips them
        Seq(hoverCard, completionEl, docCard).foreach(el.ownerDocument.body.appendChild(_))
        setup()
      case _ =>
        ()

  // ---- Public operations on a mounted editor ----

  /** The cursor position (the start of the selection), or line 1, column 1 before mounting */
  def cursor: TextPosition =
    if input == null then
      TextPosition(1, 1)
    else
      positionOf(input.selectionStart)

  /** The selected text, or an empty string */
  def selectedText: String =
    if input == null then
      ""
    else
      input.value.substring(input.selectionStart, input.selectionEnd)

  def focus(): Unit =
    if input != null then
      input.focus()

  /** Scroll to a 1-origin line, select it, and focus the editor */
  def revealLine(line: Int): Unit =
    if input != null && lines.nonEmpty then
      val i     = math.max(0, math.min(line - 1, lines.size - 1))
      val start = offsetOfLine(i)
      input.focus()
      input.setSelectionRange(start, start + lines(i).length)
      val el = lineEls(i)
      input.scrollTop = math.max(0.0, el.offsetTop - (input.clientHeight - el.offsetHeight) / 2)
      syncScroll()

  // ---- Setup ----

  private def listen(target: dom.EventTarget, event: String)(f: dom.Event => Unit): Unit =
    val g: js.Function1[dom.Event, Unit] = f
    target.addEventListener(event, g)
    cleanups += (() => target.removeEventListener(event, g))

  private def setup(): Unit =
    lines.clear()
    lineTokens.clear()
    startStates.clear()
    startStates += LineState.initial
    lineEls.clear()
    lastSynced = null
    overlay.innerHTML = ""
    gutterRowEls.clear()
    markerEls.clear()
    gutter.innerHTML = ""
    gutterInner = dom.document.createElement("div").asInstanceOf[dom.HTMLElement]
    gutterInner.className = "uni-code-gutter-inner"
    gutter.appendChild(gutterInner)
    markerLines = ArrayBuffer.empty
    currentMarkers = Seq.empty
    subscriptions = List(
      language.run { l =>
        currentLanguage = l
        closeCompletion()
        hideDocs()
        if input != null then
          if l.support ne LanguageSupport.empty then
            input.setAttribute("aria-autocomplete", "list")
          else
            input.removeAttribute("aria-autocomplete")
        retokenizeAll()
      },
      text.run(t =>
        if root != null then
          sync(t)
      ),
      markers.run(setMarkers)
    )
    // Runs after GatedText's listener, which may have put a refused edit back
    listen(input, "input") { e =>
      undoCaret.onInput(input, e)
      sync(input.value)
      onInputForCompletion(e)
    }
    listen(input, "scroll")(_ => onScroll())
    // The list and the card are fixed to the viewport, so a page or ancestor scroll moves them too
    val onPageMove: js.Function1[dom.Event, Unit] = _ => onScroll()
    dom.window.addEventListener("scroll", onPageMove, true)
    dom.window.addEventListener("resize", onPageMove)
    cleanups += { () =>
      dom.window.removeEventListener("scroll", onPageMove, true)
      dom.window.removeEventListener("resize", onPageMove)
    }
    listen(input, "keydown")(e => onKeyDown(e.asInstanceOf[dom.KeyboardEvent]))
    listen(input, "focus") { _ =>
      focusHandler.foreach(_())
      decorate()
    }
    // Every caret move: keys, clicks, and the app's setSelectionRange
    listen(dom.document, "selectionchange") { _ =>
      if input != null && dom.document.activeElement == input then
        decorate()
    }
    listen(input, "keyup") { _ =>
      describeCursorLine()
      followCaret()
    }
    listen(input, "click") { _ =>
      describeCursorLine()
      followCaret()
    }
    listen(input, "blur") { _ =>
      hideHover()
      closeCompletion()
      decorate()
    }
    listen(input, "mousemove")(e => onPointerMove(e.asInstanceOf[dom.MouseEvent]))
    listen(input, "mouseleave")(_ => scheduleHideDocs())
    listen(input, "mousedown")(_ => hideDocs())
    // Keep focus in the text while the pointer picks an item
    listen(completionEl, "mousedown")(_.preventDefault())
    listen(completionEl, "click")(onCompletionClick)
    listen(docCard, "mouseenter")(_ => clearHideTimer())
    listen(docCard, "mouseleave")(_ => scheduleHideDocs())
    // Keep focus in the text, so key bindings still work after a marker click
    listen(gutter, "mousedown")(_.preventDefault())
    listen(gutter, "click")(onGutterClick)
    listen(gutter, "mouseover")(onGutterHover)
    listen(gutter, "mouseout")(_ => hideHover())
    if wordWrap then
      val ro = dom.ResizeObserver((_, _) =>
        relayout()
        if find != null then
          find.redraw()
      )
      ro.observe(input)
      cleanups += (() => ro.disconnect())
    sync(input.value)

  end setup

  // ---- Text to overlay ----

  /**
    * Redraw the lines that differ from `t`, and re-tokenize from the first changed line until the
    * tokenizer state matches what the old text had there
    */
  private def sync(t: String): Unit =
    // Typing reaches here twice: through `text` and through the input event
    if overlay == null || t == lastSynced then
      return
    lastSynced = t
    val next   = t.split("\n", -1)
    val oldLen = lines.size
    var p      = 0
    while p < oldLen && p < next.length && lines(p) == next(p) do
      p += 1
    var s = 0
    while s < oldLen - p && s < next.length - p &&
      lines(oldLen - 1 - s) == next(next.length - 1 - s)
    do
      s += 1
    val removed = oldLen - p - s
    val added   = next.length - p - s
    if removed == 0 && added == 0 && oldLen > 0 then
      return

    // Replace lines [p, p + removed) with the new ones
    val anchor =
      if p + removed < lineEls.size then
        lineEls(p + removed)
      else
        null
    for _ <- 0 until removed do
      overlay.removeChild(lineEls(p))
      lineEls.remove(p)
      lines.remove(p)
      lineTokens.remove(p)
      startStates.remove(p + 1)
    for i <- 0 until added do
      val el = dom.document.createElement("div").asInstanceOf[dom.HTMLElement]
      el.className = "uni-code-line"
      overlay.insertBefore(el, anchor)
      lineEls.insert(p + i, el)
      lines.insert(p + i, next(p + i))
      lineTokens.insert(p + i, IndexedSeq.empty)
      startStates.insert(p + i + 1, null)
    spliceGutter(p, removed, added)
    retokenizeFrom(p, p + added)
    if markerLines.nonEmpty then
      // The first text of a mounted editor is where the app's marker lines point already
      if oldLen > 0 && markersText != t then
        shiftMarkers(p, removed, added, oldLen - s)
      placeMarkers()
    measureWrapped(p, p + added)
    layout()
    decorate()
    if find != null then
      find.textChanged()

  end sync

  /**
    * Tokenize lines from `from`, at least until `until`, then on while a line's end state differs
    * from the one stored for the next line
    */
  private def retokenizeFrom(from: Int, until: Int): Unit =
    var i    = from
    var done = false
    while !done && i < lines.size do
      val lt = currentLanguage.tokenizer.tokenizeLine(lines(i), startStates(i))
      lineTokens(i) = lt.tokens
      lineEls(i).innerHTML = SyntaxHighlighter.lineHtml(lines(i), lt.tokens)
      val unchanged = startStates(i + 1) == lt.endState
      startStates(i + 1) = lt.endState
      i += 1
      if i >= until && unchanged then
        done = true

  private def retokenizeAll(): Unit =
    if overlay != null && lines.nonEmpty then
      retokenizeFrom(0, lines.size)
      layout()
      decorate()

  // ---- Layout ----

  private def syncScroll(): Unit =
    if input != null then
      overlay.style.transform = s"translate(${-input.scrollLeft}px, ${-input.scrollTop}px)"
      decorations.style.transform = overlay.style.transform
      // The line highlight spans the visible width at any horizontal scroll
      currentLineEl.style.left = s"${input.scrollLeft}px"
      gutterInner.style.transform = s"translateY(${-input.scrollTop}px)"

  // Reads the layout once per edit; reading only after the writes keeps it to one reflow
  private def layout(): Unit =
    autoHeight.foreach { (min, max) =>
      // The overlay includes the padding; add the horizontal scrollbar and the editor's border
      val scrollbar = input.offsetHeight - input.clientHeight
      val border    = root.offsetHeight - root.clientHeight
      val content   = overlay.offsetHeight + scrollbar + border
      root.style.height = s"${math.max(min, math.min(max, content))}px"
    }
    syncScroll()

  /**
    * With wrapping, the overlay takes the text area's width (both are border-box with the same
    * padding), and each gutter row in `[from, until)` takes its line's height
    */
  private def measureWrapped(from: Int, until: Int): Unit =
    if wordWrap && input != null then
      val w = s"${input.clientWidth}px"
      if overlay.style.width != w then
        overlay.style.width = w
      val heights = (from until math.min(until, lineEls.size)).map(i => lineEls(i).offsetHeight)
      heights.indices.foreach(k => gutterRowEls(from + k).style.height = s"${heights(k)}px")

  private def relayout(): Unit =
    measureWrapped(0, lines.size)
    layout()
    decorate()

  // ---- Gutter and markers ----

  private def gutterVisible: Boolean = lineNumbers || showMarkerColumn

  private def newGutterRow(): dom.HTMLElement =
    val doc = dom.document
    val row = doc.createElement("div").asInstanceOf[dom.HTMLElement]
    row.setAttribute("class", "uni-code-gutter-row")
    if showMarkerColumn then
      row.appendChild(newMarkerSlot())
    if lineNumbers then
      val num = doc.createElement("span").asInstanceOf[dom.HTMLElement]
      // Numbered by a CSS counter, so inserting a line renumbers nothing here
      num.className = "uni-code-line-number"
      row.appendChild(num)
    row

  private def newMarkerSlot(): dom.HTMLElement =
    val slot = dom.document.createElement("span").asInstanceOf[dom.HTMLElement]
    slot.className = "uni-code-marker-slot"
    slot

  /** Mirror the overlay's splice of lines `[p, p + removed)` into `added` new lines */
  private def spliceGutter(p: Int, removed: Int, added: Int): Unit =
    // Rows carry no line text, so the first min(removed, added) rows stay as they are
    val kept   = math.min(removed, added)
    val at     = p + kept
    val anchor =
      if at + removed - kept < gutterRowEls.size then
        gutterRowEls(at + removed - kept)
      else
        null
    for _ <- 0 until removed - kept do
      gutterInner.removeChild(gutterRowEls(at))
      gutterRowEls.remove(at)
    for i <- 0 until added - kept do
      val row = newGutterRow()
      gutterInner.insertBefore(row, anchor)
      gutterRowEls.insert(at + i, row)
    gutter.style.display =
      if gutterVisible then
        ""
      else
        "none"
    gutter.style.setProperty("--uni-code-digits", math.max(2, lines.size.toString.length).toString)

  private def setMarkers(m: Seq[LineMarker]): Unit =
    if m != currentMarkers then
      currentMarkers = m
      markersText = text.get
      markerLines = ArrayBuffer.from(m.map(_.line - 1))
      // The marker column appears with the first marker and then stays, so the text doesn't shift
      if m.nonEmpty && !showMarkerColumn then
        showMarkerColumn = true
        gutterRowEls.foreach(row => row.insertBefore(newMarkerSlot(), row.firstChild))
      if root != null then
        gutter.style.display =
          if gutterVisible then
            ""
          else
            "none"
        placeMarkers()
        layout()

  private def shiftMarkers(p: Int, removed: Int, added: Int, oldSuffixStart: Int): Unit =
    for i <- markerLines.indices do
      val l = markerLines(i)
      if l >= oldSuffixStart then
        markerLines(i) = l + added - removed
      else if l >= p then
        markerLines(i) = p + math.max(0, math.min(l - p, added - 1))

  // Costs one DOM change per marker, whatever the line count
  private def placeMarkers(): Unit =
    markerEls.foreach(el =>
      if el.parentNode != null then
        el.parentNode.removeChild(el)
    )
    markerEls.clear()
    if showMarkerColumn then
      val placed = scala.collection.mutable.HashSet.empty[Int]
      markerLines
        .zipWithIndex
        .foreach { (line, index) =>
          if line >= 0 && line < gutterRowEls.size && placed.add(line) then
            val m  = currentMarkers(index)
            val mk = dom.document.createElement("span").asInstanceOf[dom.HTMLElement]
            mk.className =
              s"uni-code-marker uni-code-marker--${m.kind}" + (
                if m.clickable then
                  " uni-code-marker--clickable"
                else
                  ""
              )
            mk.setAttribute("data-index", index.toString)
            gutterRowEls(line).firstElementChild.appendChild(mk)
            markerEls += mk
        }

  private def markerIndexAt(e: dom.Event): Option[Int] =
    e.target match
      case el: dom.Element if el.classList.contains("uni-code-marker") =>
        el.getAttribute("data-index").toIntOption.filter(_ < currentMarkers.size)
      case _ =>
        None

  private def onGutterClick(e: dom.Event): Unit = markerIndexAt(e).foreach { i =>
    if currentMarkers(i).clickable then
      markerClickHandler.foreach(_(i))
  }

  private def onGutterHover(e: dom.Event): Unit = markerIndexAt(e).foreach { i =>
    val msg = currentMarkers(i).message
    if msg.nonEmpty then
      showHover(e.target.asInstanceOf[dom.Element], msg)
  }

  private def showHover(anchor: dom.Element, msg: String): Unit =
    if msg.nonEmpty && hoverCard != null then
      val r = anchor.getBoundingClientRect()
      hoverCard.textContent = msg
      hoverCard.style.left = s"${r.right + 6}px"
      hoverCard.style.top = s"${r.top}px"
      hoverCard.setAttribute("data-state", "open")

  private def hideHover(): Unit =
    if hoverCard != null then
      hoverCard.removeAttribute("data-state")

  // ---- Keys and editing helpers ----

  private def readOnly: Boolean = input.readOnly

  private def onKeyDown(e: dom.KeyboardEvent): Unit =
    if Keyboard.isComposing(e) then
      return
    val docsWereOpen = docsOpen
    hideDocs()
    val plainEsc = e.key == "Escape" && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey
    if completionKey(e) || (docsWereOpen && plainEsc) then
      // Consumed, so an Esc that closes the list doesn't arm Esc-then-Tab
      e.preventDefault()
      escaped = false
      return
    val press = KeyPress(e.key, e.code, e.metaKey, e.ctrlKey, e.shiftKey, e.altKey)
    keys.press(press) match
      case Some(Right(action)) =>
        e.preventDefault()
        escaped = false
        action()
        // An action may have changed the text
        followCaret()
      case Some(Left(_)) =>
        e.preventDefault()
      case None =>
        val wasEscaped = escaped
        escaped = e.key == "Escape"
        hideHover()
        if findKey(e) || markerKey(e) || (!readOnly && edit(e, wasEscaped)) then
          e.preventDefault()
        else if !readOnly && (support ne LanguageSupport.empty) && completionShortcut(e) then
          e.preventDefault()
          escaped = false
          requestCompletion()

  end onKeyDown

  /** Mod-F opens the find bar, and Alt-Mod-F or Ctrl-H its replace row; Esc closes it */
  private def findKey(e: dom.KeyboardEvent): Boolean =
    val replaceKey = CodeFind.isReplaceKey(e, macPlatform)
    if replaceKey || CodeFind.isFindKey(e, macPlatform) then
      if find == null then
        find = CodeFind(
          root,
          input,
          overlay,
          decorations,
          lines,
          lineEls,
          (start, end, s, caret) => replace(start, end, s, caret),
          revealCaret,
          relayout,
          macPlatform
        )
      find.open(replaceKey)
      true
    else
      if e.key == "Escape" && find != null && find.isOpen then
        // Not consumed, so Esc then Tab still leaves the editor
        find.close()
      false

  /**
    * F8 and Shift-F8 move to the next and previous marker and show its message; Alt-Enter activates
    * a clickable marker on the cursor line. True when the key was handled.
    */
  private def markerKey(e: dom.KeyboardEvent): Boolean =
    val noMods = !e.ctrlKey && !e.metaKey && !e.altKey
    if markerLines.isEmpty then
      false
    else if e.key == "F8" && noMods then
      val line   = cursorLineIndex
      val sorted = markerLines.zipWithIndex.filter(_._1 < lines.size).sortBy(_._1)
      val target =
        if e.shiftKey then
          sorted.reverse.find(_._1 < line).orElse(sorted.lastOption)
        else
          sorted.find(_._1 > line).orElse(sorted.headOption)
      target.foreach { (l, index) =>
        val start = offsetOfLine(l)
        input.setSelectionRange(start, start)
        revealCaret()
        syncScroll()
        describeCursorLine()
        markerEls
          .find(_.getAttribute("data-index") == index.toString)
          .foreach(mk => showHover(mk, currentMarkers(index).message))
      }
      true
    else if e.key == "Enter" && e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey then
      markerOnLine(cursorLineIndex) match
        case Some(index) if currentMarkers(index).clickable =>
          markerClickHandler.foreach(_(index))
          true
        case _ =>
          false
    else
      false
    end if

  end markerKey

  private def markerOnLine(line: Int): Option[Int] =
    val i = markerLines.indexOf(line)
    if i >= 0 then
      Some(i)
    else
      None

  private def cursorLineIndex: Int =
    var off = input.selectionStart
    var i   = 0
    while i < lines.size - 1 && off > lines(i).length do
      off -= lines(i).length + 1
      i += 1
    i

  // Puts the cursor line's marker message where the text field's aria-describedby points
  private def describeCursorLine(): Unit =
    if root != null then
      val msg =
        if markerLines.isEmpty then
          ""
        else
          markerOnLine(cursorLineIndex).map(currentMarkers(_).message).getOrElse("")
      val sr = root.querySelector(".uni-code-sr")
      if sr != null && sr.textContent != msg then
        sr.textContent = msg

  /** Apply an editing helper for the key; true when the key was handled */
  private def edit(e: dom.KeyboardEvent, wasEscaped: Boolean): Boolean =
    val plain                = !e.ctrlKey && !e.metaKey && !e.altKey
    val v                    = input.value
    val start                = input.selectionStart
    val end                  = input.selectionEnd
    val lang                 = currentLanguage
    val before: Option[Char] =
      if start > 0 then
        Some(v.charAt(start - 1))
      else
        None
    val after: Option[Char] =
      if end < v.length then
        Some(v.charAt(end))
      else
        None
    e.key match
      case "Tab" if plain && !wasEscaped =>
        if e.shiftKey then
          outdentLines(start, end)
        else if v.substring(start, end).contains('\n') then
          indentLines(start, end)
        else
          replace(start, end, indentUnit, start + indentUnit.length)
        true
      case "Enter" if plain && !e.shiftKey =>
        val lineStart = v.lastIndexOf('\n', start - 1) + 1
        val indent    = v.substring(lineStart, start).takeWhile(c => c == ' ' || c == '\t')
        val opens     = before.flatMap(b =>
          lang.closingPairs.find(p => p.open == b && p.open != p.close)
        )
        opens match
          case Some(pair) if after.contains(pair.close) =>
            val inner = s"\n${indent}${indentUnit}"
            replace(start, end, s"${inner}\n${indent}", start + inner.length)
          case Some(_) =>
            val inner = s"\n${indent}${indentUnit}"
            replace(start, end, inner, start + inner.length)
          case None =>
            val from = AutoIndent.enterFrom(v, start, end)
            replace(from, end, s"\n${indent}", from + 1 + indent.length)
        true
      case "Backspace" if plain && start == end =>
        (before, after) match
          case (Some(b), Some(a)) if lang.closingPairs.exists(p => p.open == b && p.close == a) =>
            replace(start - 1, end + 1, "", start - 1)
            true
          case _ =>
            false
      case "ArrowUp" | "ArrowDown" if e.altKey && !e.ctrlKey && !e.metaKey =>
        moveLines(start, end, up = e.key == "ArrowUp", copy = e.shiftKey)
        true
      case "/" if (e.metaKey || e.ctrlKey) && !e.altKey && lang.lineComment.nonEmpty =>
        toggleComment(start, end, lang.lineComment.get)
        true
      case k if k.length == 1 && plain =>
        val c       = k.head
        val closing = lang.closingPairs.find(_.close == c)
        val opening = lang.closingPairs.find(_.open == c)
        if start == end && closing.nonEmpty && after.contains(c) &&
          (opening.isEmpty || atStringEnd(start))
        then
          // Type over the closing character the editor inserted
          input.setSelectionRange(start + 1, start + 1)
          true
        else if start == end && closing.nonEmpty && alignClosing(start, c) then
          true
        else
          opening match
            case Some(pair) if start != end =>
              val sel = v.substring(start, end)
              replace(start, end, s"${pair.open}${sel}${pair.close}", start + 1, end + 1)
              true
            case Some(pair) =>
              val inSkipped = pair.notIn.exists(k => insideToken(start, k))
              val nextOk    = after.forall(a =>
                a.isWhitespace || lang.closingPairs.exists(_.close == a)
              )
              val wordBefore = pair.open == pair.close && before.exists(_.isLetterOrDigit)
              if !inSkipped && nextOk && !wordBefore then
                replace(start, end, s"${pair.open}${pair.close}", start + 1)
                true
              else
                false
            case None =>
              false
      case _ =>
        false
    end match

  end edit

  /** Line a closing bracket typed on a line of only indent up with its opening bracket's line */
  private def alignClosing(caret: Int, close: Char): Boolean =
    val pairs  = currentLanguage.closingPairs
    val inText = insideToken(caret, TokenKind.Comment) || insideToken(caret, TokenKind.String)
    if inText then
      false
    else
      AutoIndent.closingIndent(input.value, caret, close, lines, lineTokens, pairs) match
        case Some((from, to, indent)) =>
          replace(from, to, s"${indent}${close}", from + indent.length + 1)
          true
        case None =>
          false

  /** True when the character before `offset` belongs to a token of `kind` */
  private def insideToken(offset: Int, kind: TokenKind): Boolean =
    val pos = positionOf(offset)
    val i   = pos.line - 1
    val col = pos.column - 1
    i < lineTokens.size &&
    lineTokens(i).exists(t => t.kind == kind && t.start < col && col <= t.end)

  /** True when `offset` is just before the closing quote of a string token */
  private def atStringEnd(offset: Int): Boolean =
    val pos = positionOf(offset)
    val i   = pos.line - 1
    val col = pos.column - 1
    i < lineTokens.size &&
    lineTokens(i).exists(t => t.kind == TokenKind.String && t.start < col && t.end == col + 1)

  private def lineRange(start: Int, end: Int): (Int, Int) =
    val v    = input.value
    val from = v.lastIndexOf('\n', start - 1) + 1
    // A selection that ends at a line start leaves that line out
    val last =
      if end > start && end > 0 && v.charAt(end - 1) == '\n' then
        end - 1
      else
        end
    val to =
      v.indexOf('\n', last) match
        case -1 =>
          v.length
        case n =>
          n
    (from, to)

  private def mapLines(start: Int, end: Int)(f: String => String): Unit =
    val (from, to) = lineRange(start, end)
    val block      = input.value.substring(from, to)
    val updated    = block.split("\n", -1).map(f).mkString("\n")
    if updated != block then
      if start == end then
        // A collapsed caret stays a caret, moved by what changed before it on its line
        val caret = math.max(from, start + updated.length - block.length)
        replace(from, to, updated, caret)
      else
        replace(from, to, updated, from, from + updated.length)

  private def indentLines(start: Int, end: Int): Unit =
    mapLines(start, end)(l => s"${indentUnit}${l}")

  private def outdentLines(start: Int, end: Int): Unit =
    mapLines(start, end) { l =>
      if l.startsWith(indentUnit) then
        l.substring(indentUnit.length)
      else if l.startsWith("\t") then
        l.substring(1)
      else
        l.dropWhile(_ == ' ')
    }

  private def toggleComment(start: Int, end: Int, prefix: String): Unit =
    val (from, to) = lineRange(start, end)
    val ls         = input.value.substring(from, to).split("\n", -1).toSeq
    val code       = ls.filter(_.trim.nonEmpty)
    val commented  = code.nonEmpty && code.forall(_.trim.startsWith(prefix))
    mapLines(start, end) { l =>
      if l.trim.isEmpty then
        l
      else
        val indent = l.takeWhile(_.isWhitespace)
        val rest   = l.substring(indent.length)
        if commented then
          s"${indent}${rest.stripPrefix(prefix).stripPrefix(" ")}"
        else
          s"${indent}${prefix} ${rest}"
    }

  /** Move the lines of `[start, end)` one line up or down, or copy them above or below */
  private def moveLines(start: Int, end: Int, up: Boolean, copy: Boolean): Unit =
    val v          = input.value
    val (from, to) = lineRange(start, end)
    val block      = v.substring(from, to)
    if copy && up then
      replace(from, from, s"${block}\n", start, end)
    else if copy then
      val d = block.length + 1
      replace(to, to, s"\n${block}", start + d, end + d)
    else if up && from > 0 then
      val prevStart = v.lastIndexOf('\n', from - 2) + 1
      val prev      = v.substring(prevStart, from - 1)
      val d         = prev.length + 1
      replace(prevStart, to, s"${block}\n${prev}", start - d, end - d)
    else if !up && to < v.length then
      val nextEnd =
        v.indexOf('\n', to + 1) match
          case -1 =>
            v.length
          case n =>
            n
      val next = v.substring(to + 1, nextEnd)
      val d    = next.length + 1
      replace(from, nextEnd, s"${next}\n${block}", start + d, end + d)
    revealCaret()

  /** Scroll the caret's line into view when it is outside, as after F8 */
  private def revealCaret(): Unit =
    val el = lineEls(math.min(cursorLineIndex, lineEls.size - 1))
    if el.offsetTop < input.scrollTop ||
      el.offsetTop + el.offsetHeight > input.scrollTop + input.clientHeight
    then
      input.scrollTop = math.max(0.0, el.offsetTop - (input.clientHeight - el.offsetHeight) / 2)
      syncScroll()

  // ---- Cursor line and bracket highlights ----

  /** Show the cursor line and matching brackets of a focused editor with a collapsed caret */
  private def decorate(): Unit =
    if input != null && lines.nonEmpty then
      val caret  = input.selectionStart
      val active = dom.document.activeElement == input && caret == input.selectionEnd
      // The caret's line and column, from the line lengths without copying the text
      var line = 0
      var col  = caret
      while active && line < lines.size - 1 && col > lines(line).length do
        col -= lines(line).length + 1
        line += 1
      val pair =
        if active then
          BracketMatch.find(lines, lineTokens, line, col, currentLanguage.closingPairs)
        else
          None
      // Read every box before writing styles, for one layout pass
      val lineBox =
        if active && line < lineEls.size then
          Some((lineEls(line).offsetTop, lineEls(line).offsetHeight))
        else
          None
      val base       = overlay.getBoundingClientRect()
      val bracketBox = pair
        .toSeq
        .flatMap(p => Seq(p._1, p._2))
        .map((l, c) => charBox(textNodes(lineEls(l)), c))
      lineBox match
        case Some((top, height)) =>
          currentLineEl.style.top = s"${top}px"
          currentLineEl.style.height = s"${height}px"
          currentLineEl.setAttribute("data-state", "visible")
        case None =>
          currentLineEl.removeAttribute("data-state")
      bracketEls
        .zipAll(bracketBox, null, None)
        .foreach {
          case (box, Some(r)) if box != null =>
            box.style.left = s"${r.left - base.left}px"
            box.style.top = s"${r.top - base.top}px"
            box.style.width = s"${r.width}px"
            box.style.height = s"${r.height}px"
            box.setAttribute("data-state", "visible")
          case (box, _) if box != null =>
            box.removeAttribute("data-state")
          case _ =>
            ()
        }

  end decorate

  /**
    * Replace `[start, end)` with `s` through the browser's editing command, so the change lands in
    * the undo history, then select `[caret, caretEnd)`
    */
  private def replace(start: Int, end: Int, s: String, caret: Int, caretEnd: Int = -1): Unit =
    val before    = input.value
    val selBefore = (input.selectionStart, input.selectionEnd)
    input.setSelectionRange(start, end)
    val done =
      if s.isEmpty then
        dom.document.execCommand("delete", false, null)
      else
        dom.document.execCommand("insertText", false, s)
    if !done then
      // No editing command (outside a browser): edit the value, which resets undo
      input.value = input.value.substring(0, start) + s + input.value.substring(end)
      input.dispatchEvent(
        dom.Event(
          "input",
          new dom.EventInit:
            bubbles = true
        )
      )
    val ce =
      if caretEnd < 0 then
        caret
      else
        caretEnd
    input.setSelectionRange(caret, ce)
    if done then
      undoCaret.recorded(before, selBefore, input.value, (caret, ce))
    else
      undoCaret.reset(input.value)

  // ---- Completion ----

  private def onScroll(): Unit =
    syncScroll()
    if find != null then
      find.redraw()
    hideDocs()
    if completionVisible then
      // The word moved, so measure it again
      completionAnchor = caretBox(completionStart)
      placeCompletion()

  private def support: LanguageSupport = currentLanguage.support

  private def completionVisible: Boolean = completionOpen && shownItems.nonEmpty

  // Ctrl-Space (a literal Ctrl, also on macOS), or Alt-Esc, since macOS takes Ctrl-Space for
  // switching input sources by default
  private def completionShortcut(e: dom.KeyboardEvent): Boolean =
    val ctrlSpace =
      e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey && (e.key == " " || e.code == "Space")
    val altEsc = e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey && e.key == "Escape"
    ctrlSpace || altEsc

  /** The keys an open list takes; true when the key was handled */
  private def completionKey(e: dom.KeyboardEvent): Boolean =
    if !completionVisible || e.ctrlKey || e.metaKey || e.altKey || e.shiftKey then
      false
    else
      e.key match
        case "ArrowDown" =>
          setActive((activeItem + 1) % shownItems.size)
          true
        case "ArrowUp" =>
          setActive((activeItem - 1 + shownItems.size) % shownItems.size)
          true
        case "Enter" | "Tab" =>
          accept(activeItem)
          true
        case "Escape" =>
          closeCompletion()
          true
        case _ =>
          false

  /** Ask the language for items at the caret, and open the list on its answer */
  private def requestCompletion(): Unit =
    if input != null then
      val v     = input.value
      val caret = input.selectionStart
      closeCompletion()
      completionOpen = true
      completionStart = wordStart(v, caret)
      // Closing cancelled the previous request, so a slow answer can't replace this list
      completionRequest = support
        .complete(v, caret)
        .run { items =>
          if completionOpen then
            completionItems = items
            shownWord = null
            // The text may have changed while the answer was pending
            followCaret()
        }

  private def onInputForCompletion(e: dom.Event): Unit =
    if !inserting && input != null && !readOnly then
      val ev      = e.asInstanceOf[js.Dynamic]
      val typed   = ev.inputType.asInstanceOf[js.UndefOr[String]].toOption.contains("insertText")
      val data    = ev.data.asInstanceOf[js.UndefOr[String | Null]].toOption.orNull
      val caret   = input.selectionStart
      val trigger =
        typed && data != null && data.length == 1 && caret > 0 &&
          input.value.charAt(caret - 1) == data.charAt(0) &&
          support.triggerCharacters.contains(data.charAt(0))
      if trigger then
        requestCompletion()
      else
        followCaret()

  /** Narrow the list to the word the caret is in, or close it once the caret leaves that word */
  private def followCaret(): Unit =
    if completionOpen && input != null then
      val v      = input.value
      val caret  = input.selectionStart
      val inWord =
        input.selectionEnd == caret && caret >= completionStart && caret <= v.length &&
          (completionStart until caret).forall(i => isWordChar(v.charAt(i)))
      if inWord then
        refilter()
      else
        closeCompletion()

  private def refilter(): Unit =
    val word = input.value.substring(completionStart, input.selectionStart)
    if word != shownWord then
      shownWord = word
      shownItems = CompletionItem.filter(completionItems, word).take(maxCompletionItems)
      activeItem = 0
      renderCompletion()

  private def renderCompletion(): Unit =
    if completionEl != null then
      completionEl.innerHTML = ""
      if shownItems.isEmpty then
        // Hidden, not closed: Backspace can bring matches back
        completionEl.removeAttribute("data-state")
        input.removeAttribute("aria-activedescendant")
        input.removeAttribute("aria-controls")
      else
        val doc = dom.document
        shownItems
          .zipWithIndex
          .foreach { (item, i) =>
            val row = doc.createElement("div")
            row.setAttribute("class", "uni-code-completion-item")
            row.id = s"${completionId}-${i}"
            row.setAttribute("role", "option")
            row.setAttribute("data-index", i.toString)
            val kind = doc.createElement("span")
            kind.setAttribute(
              "class",
              s"uni-code-completion-kind uni-code-completion-kind--${item.kind.cssName}"
            )
            kind.setAttribute("title", item.kind.toString)
            kind.textContent = item.kind.tag
            row.appendChild(kind)
            val name = doc.createElement("span")
            name.setAttribute("class", "uni-code-completion-label")
            name.textContent = item.label
            row.appendChild(name)
            if item.detail.nonEmpty then
              val detail = doc.createElement("span")
              detail.setAttribute("class", "uni-code-completion-detail")
              detail.textContent = item.detail
              row.appendChild(detail)
            completionEl.appendChild(row)
          }
        val wasOpen = completionEl.hasAttribute("data-state")
        completionEl.setAttribute("data-state", "open")
        input.setAttribute("aria-controls", completionId)
        setActive(activeItem)
        if !wasOpen then
          completionAnchor = caretBox(completionStart)
        placeCompletion()
      end if

  private def setActive(i: Int): Unit =
    val rows = completionEl.children
    if activeItem < rows.length then
      rows(activeItem).removeAttribute("data-active")
      rows(activeItem).setAttribute("aria-selected", "false")
    activeItem = i
    if i < rows.length then
      val row = rows(i).asInstanceOf[dom.HTMLElement]
      row.setAttribute("data-active", "true")
      row.setAttribute("aria-selected", "true")
      input.setAttribute("aria-activedescendant", row.id)
      if row.offsetTop < completionEl.scrollTop then
        completionEl.scrollTop = row.offsetTop
      else if row.offsetTop + row.offsetHeight > completionEl.scrollTop + completionEl.clientHeight
      then
        completionEl.scrollTop = row.offsetTop + row.offsetHeight - completionEl.clientHeight

  /** Put the list under the word start, or above it when there is no room below */
  private def placeCompletion(): Unit =
    if completionVisible then
      completionAnchor match
        case Some(b) =>
          val view = input.getBoundingClientRect()
          if b.bottom <= view.top || b.y >= view.bottom then
            // The word scrolled out of the text area
            closeCompletion()
          else
            val p = Anchored.place(
              b,
              completionEl.offsetWidth,
              completionEl.offsetHeight,
              Rect.viewport,
              Side.Bottom,
              offset = 2
            )
            completionEl.style.left = s"${p.x}px"
            completionEl.style.top = s"${p.y}px"
        case None =>
          closeCompletion()

  private def accept(i: Int): Unit = shownItems
    .lift(i)
    .foreach { item =>
      val caret          = input.selectionStart
      val start          = completionStart
      val (insert, back) = CompletionItem.expandSnippet(item.textToInsert)
      closeCompletion()
      inserting = true
      try replace(start, caret, insert, start + back)
      finally inserting = false
    }

  private def onCompletionClick(e: dom.Event): Unit =
    e.target match
      case el: dom.Element =>
        val row = el.closest(".uni-code-completion-item")
        if row != null then
          row.getAttribute("data-index").toIntOption.foreach(accept)
      case _ =>
        ()

  private def closeCompletion(): Unit =
    completionOpen = false
    completionRequest.cancel
    completionRequest = Cancelable.empty
    completionItems = Seq.empty
    shownItems = Seq.empty
    shownWord = null
    completionAnchor = None
    if completionEl != null then
      completionEl.removeAttribute("data-state")
      completionEl.innerHTML = ""
    if input != null then
      input.removeAttribute("aria-activedescendant")
      input.removeAttribute("aria-controls")

  // ---- Hover ----

  private def docsOpen: Boolean = docCard != null && docCard.hasAttribute("data-state")

  private def onPointerMove(e: dom.MouseEvent): Unit =
    if (support ne LanguageSupport.empty) && e.buttons == 0 then
      val x = e.clientX
      val y = e.clientY
      dom.window.clearTimeout(hoverTimer)
      val inRange = hoverRange.exists(r =>
        offsetAtPoint(x, y).exists(o => o >= r.start && o < r.end)
      )
      if inRange then
        clearHideTimer()
      else
        // The answer for the old position no longer applies
        hoverRequest.cancel
        hoverRequest = Cancelable.empty
        if docsOpen && hideTimer < 0 then
          // A delay, so the pointer can move onto the card
          scheduleHideDocs()
        hoverTimer = dom.window.setTimeout(() => hoverAt(x, y), hoverDelayMillis)

  private def hoverAt(x: Double, y: Double): Unit =
    if input != null then
      offsetAtPoint(x, y) match
        case None =>
          closeDocCard()
        case Some(offset) =>
          hoverRequest.cancel
          val v = input.value
          hoverRequest = support
            .hover(v, offset)
            .run {
              case Some(info) if input != null && input.value == v =>
                showDocs(info, offset)
              case _ =>
                closeDocCard()
            }

  private def showDocs(info: HoverInfo, offset: Int): Unit =
    val range = info.range.getOrElse(TextRange(offset, offset + 1))
    caretBox(range.start).foreach { b =>
      clearHideTimer()
      hoverRange = Some(range)
      docCard.innerHTML = Markdown.toHtml(info.markdown)
      docCard.scrollTop = 0
      docCard.setAttribute("data-state", "open")
      val p = Anchored.place(
        b,
        docCard.offsetWidth,
        docCard.offsetHeight,
        Rect.viewport,
        Side.Top,
        offset = 4
      )
      docCard.style.left = s"${p.x}px"
      docCard.style.top = s"${p.y}px"
    }

  private def scheduleHideDocs(): Unit =
    dom.window.clearTimeout(hoverTimer)
    clearHideTimer()
    hideTimer = dom
      .window
      .setTimeout(
        () =>
          hideTimer = -1
          closeDocCard()
        ,
        hideDelayMillis
      )

  private def clearHideTimer(): Unit =
    if hideTimer >= 0 then
      dom.window.clearTimeout(hideTimer)
      hideTimer = -1

  private def closeDocCard(): Unit =
    hoverRequest.cancel
    hoverRequest = Cancelable.empty
    hoverRange = None
    if docCard != null then
      docCard.removeAttribute("data-state")

  /** Close the hover card and drop a pending hover */
  private def hideDocs(): Unit =
    dom.window.clearTimeout(hoverTimer)
    clearHideTimer()
    closeDocCard()

  // ---- Pointer and caret geometry, measured on the overlay lines ----

  /** The text nodes of an overlay line with their start columns */
  private def textNodes(line: dom.HTMLElement): ArrayBuffer[(dom.Node, Int)] =
    val out                     = ArrayBuffer.empty[(dom.Node, Int)]
    var col                     = 0
    def walk(n: dom.Node): Unit =
      if n.nodeType == dom.Node.TEXT_NODE then
        out += (n -> col)
        col += n.textContent.length
      else
        val cs = n.childNodes
        var i  = 0
        while i < cs.length do
          walk(cs(i))
          i += 1
    walk(line)
    out

  /** The screen box of character `col` of an overlay line */
  private def charBox(nodes: ArrayBuffer[(dom.Node, Int)], col: Int): Option[dom.DOMRect] =
    var k = nodes.size - 1
    while k > 0 && nodes(k)._2 > col do
      k -= 1
    if k < 0 then
      None
    else
      val (node, start) = nodes(k)
      val range         = dom.document.createRange()
      range.setStart(node, col - start)
      range.setEnd(node, col - start + 1)
      val rects = range.getClientRects()
      Some(
        if rects.length > 0 then
          rects(0)
        else
          range.getBoundingClientRect()
      )

  /**
    * The screen box of the character at `offset`: its left edge, or the end of its line when it is
    * a line break
    */
  private def caretBox(offset: Int): Option[Rect] =
    if lineEls.isEmpty then
      None
    else
      val pos = positionOf(offset)
      val i   = math.min(pos.line - 1, lineEls.size - 1)
      val col = pos.column - 1
      val len = lines(i).length
      if len == 0 then
        val r = lineEls(i).getBoundingClientRect()
        Some(Rect(r.left, r.top, 0, r.height))
      else
        val nodes = textNodes(lineEls(i))
        if col < len then
          charBox(nodes, col).map(r => Rect(r.left, r.top, 0, r.height))
        else
          charBox(nodes, len - 1).map(r => Rect(r.right, r.top, 0, r.height))

  /**
    * The text offset of the character under a screen point, or `None` past a line's end. Lines are
    * found by binary search on their boxes, then the character by binary search on character boxes,
    * which keep reading order with word wrap too.
    */
  private def offsetAtPoint(x: Double, y: Double): Option[Int] =
    if lineEls.isEmpty then
      None
    else
      var lo = 0
      var hi = lineEls.size - 1
      while lo < hi do
        val mid = (lo + hi) / 2
        if lineEls(mid).getBoundingClientRect().bottom <= y then
          lo = mid + 1
        else
          hi = mid
      val line = lineEls(lo).getBoundingClientRect()
      val len  = lines(lo).length
      if y < line.top || y >= line.bottom || len == 0 then
        None
      else
        val nodes              = textNodes(lineEls(lo))
        var a                  = 0
        var b                  = len - 1
        var found: Option[Int] = None
        while found.isEmpty && a <= b do
          val m = (a + b) / 2
          charBox(nodes, m) match
            case Some(r) if y >= r.bottom || (y >= r.top && x >= r.right) =>
              a = m + 1
            case Some(r) if y < r.top || x < r.left =>
              b = m - 1
            case Some(_) =>
              found = Some(m)
            case None =>
              b = -1
        found.map(offsetOfLine(lo) + _)

  // ---- Offsets ----

  private def offsetOfLine(i: Int): Int =
    var off = 0
    var j   = 0
    while j < i do
      off += lines(j).length + 1
      j += 1
    off

  private def positionOf(offset: Int): TextPosition =
    val v      = input.value
    val before = v.substring(0, math.min(offset, v.length))
    val line   = before.count(_ == '\n') + 1
    val col    = before.length - (before.lastIndexOf('\n') + 1) + 1
    TextPosition(line, col)

end CodeEditor

// ⌘ is the Mod key on macOS, Ctrl elsewhere
private lazy val macPlatform: Boolean =
  val platform = dom.window.navigator.platform
  platform != null && platform.toUpperCase.contains("MAC")

private var describedIds = 0

private val maxCompletionItems = 100
private val hoverDelayMillis   = 300
private val hideDelayMillis    = 200

private def isWordChar(c: Char): Boolean = c.isLetterOrDigit || c == '_'

/** The start of the word that ends at `caret` */
private def wordStart(v: String, caret: Int): Int =
  var i = caret
  while i > 0 && isWordChar(v.charAt(i - 1)) do
    i -= 1
  i

private def nextDescribedId(): String =
  describedIds += 1
  s"uni-code-described-${describedIds}"
