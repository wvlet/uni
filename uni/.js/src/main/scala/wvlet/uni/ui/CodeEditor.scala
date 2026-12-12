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
import wvlet.uni.text.syntax.{Language, LineState, SyntaxHighlighter, Token, TokenKind}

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
  * indent on Enter, Tab to indent, and Mod-/ to comment lines out. Esc and then Tab moves focus out
  * of the editor.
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
  private var root: dom.HTMLElement           = null
  private var input: dom.html.TextArea        = null
  private var overlay: dom.HTMLElement        = null
  private var gutterInner: dom.HTMLElement    = null
  private val gutterRowEls                    = ArrayBuffer.empty[dom.HTMLElement]
  private val markerEls                       = ArrayBuffer.empty[dom.Element]
  private var gutter: dom.HTMLElement         = null
  private var hoverCard: dom.HTMLElement      = null
  private val lines                           = ArrayBuffer.empty[String]
  private val lineTokens                      = ArrayBuffer.empty[IndexedSeq[Token]]
  private val startStates                     = ArrayBuffer(LineState.initial)
  private val lineEls                         = ArrayBuffer.empty[dom.HTMLElement]
  private var currentLanguage: Language       = Language.plainText
  private var markerLines: ArrayBuffer[Int]   = ArrayBuffer.empty
  private var currentMarkers: Seq[LineMarker] = Seq.empty
  private var showMarkerColumn                = false
  private var escaped                         = false
  private var lastSynced: String              = null
  // The text the current markers were set for; markers set for the new text need no shift
  private var markersText: String = null
  private val describedId         = nextDescribedId()
  private var subscriptions       = List.empty[Cancelable]
  private val cleanups            = ArrayBuffer.empty[() => Unit]
  private lazy val keys           = KeyMatcher(keyBindings, macPlatform)

  override def beforeRender: Unit = field.mount()

  override def beforeUnmount: Unit =
    field.unmount()
    subscriptions.foreach(_.cancel)
    subscriptions = Nil
    cleanups.foreach(_())
    cleanups.clear()
    if hoverCard != null && hoverCard.parentNode != null then
      hoverCard.parentNode.removeChild(hoverCard)
    hoverCard = null
    root = null
    input = null

  override def render: RxElement = div(
    cls          -> "uni-code-editor",
    data("wrap") -> wordWrap.toString,
    autoHeight.map(_ => data("auto-height") -> "true").getOrElse(DomNode.empty),
    div(cls -> "uni-code-gutter", ariaHidden -> "true"),
    div(
      cls -> "uni-code-body",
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
    span(cls -> "uni-code-sr", id      -> describedId),
    div(cls  -> "uni-code-hover", role -> "tooltip")
  )

  override def onMount(node: Any): Unit =
    node match
      case AnyRealm.HTMLElement(el) =>
        root = el
        input = el.querySelector(".uni-code-input").asInstanceOf[dom.html.TextArea]
        overlay = el.querySelector(".uni-code-overlay").asInstanceOf[dom.HTMLElement]
        gutter = el.querySelector(".uni-code-gutter").asInstanceOf[dom.HTMLElement]
        hoverCard = el.querySelector(".uni-code-hover").asInstanceOf[dom.HTMLElement]
        // At the end of <body>, like other uni-ui overlays, so no ancestor's overflow clips it
        el.ownerDocument.body.appendChild(hoverCard)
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
        retokenizeAll()
      },
      text.run(t =>
        if root != null then
          sync(t)
      ),
      markers.run(setMarkers)
    )
    // Runs after GatedText's listener, which may have put a refused edit back
    listen(input, "input")(_ => sync(input.value))
    listen(input, "scroll")(_ => syncScroll())
    listen(input, "keydown")(e => onKeyDown(e.asInstanceOf[dom.KeyboardEvent]))
    listen(input, "focus")(_ => focusHandler.foreach(_()))
    listen(input, "keyup")(_ => describeCursorLine())
    listen(input, "click")(_ => describeCursorLine())
    listen(input, "blur")(_ => hideHover())
    // Keep focus in the text, so key bindings still work after a marker click
    listen(gutter, "mousedown")(_.preventDefault())
    listen(gutter, "click")(onGutterClick)
    listen(gutter, "mouseover")(onGutterHover)
    listen(gutter, "mouseout")(_ => hideHover())
    if wordWrap then
      val ro = dom.ResizeObserver((_, _) =>
        measureWrapped(0, lines.size)
        layout()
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

  // ---- Layout ----

  private def syncScroll(): Unit =
    if input != null then
      overlay.style.transform = s"translate(${-input.scrollLeft}px, ${-input.scrollTop}px)"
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

  // ---- Gutter and markers ----

  private def gutterVisible: Boolean = lineNumbers || showMarkerColumn

  private def newGutterRow(): dom.HTMLElement =
    val doc = dom.document
    val row = doc.createElement("div").asInstanceOf[dom.HTMLElement]
    row.className = "uni-code-gutter-row"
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
    val press = KeyPress(e.key, e.code, e.metaKey, e.ctrlKey, e.shiftKey, e.altKey)
    keys.press(press) match
      case Some(Right(action)) =>
        e.preventDefault()
        escaped = false
        action()
      case Some(Left(_)) =>
        e.preventDefault()
      case None =>
        val wasEscaped = escaped
        escaped = e.key == "Escape"
        hideHover()
        if markerKey(e) || (!readOnly && edit(e, wasEscaped)) then
          e.preventDefault()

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
        val el = lineEls(l)
        if el.offsetTop < input.scrollTop ||
          el.offsetTop + el.offsetHeight > input.scrollTop + input.clientHeight
        then
          input.scrollTop = math.max(0.0, el.offsetTop - (input.clientHeight - el.offsetHeight) / 2)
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
            replace(start, end, s"\n${indent}", start + 1 + indent.length)
        true
      case "Backspace" if plain && start == end =>
        (before, after) match
          case (Some(b), Some(a)) if lang.closingPairs.exists(p => p.open == b && p.close == a) =>
            replace(start - 1, end + 1, "", start - 1)
            true
          case _ =>
            false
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

  /**
    * Replace `[start, end)` with `s` through the browser's editing command, so the change lands in
    * the undo history, then select `[caret, caretEnd)`
    */
  private def replace(start: Int, end: Int, s: String, caret: Int, caretEnd: Int = -1): Unit =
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

private def nextDescribedId(): String =
  describedIds += 1
  s"uni-code-described-${describedIds}"
