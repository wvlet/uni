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
import wvlet.uni.text.syntax.{Language, LanguageSupport, Token, TokenKind}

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
  *
  * [[withFolding]] lets people close blocks of a read-only editor.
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
    changeHandler: ChangeHandler = ChangeGate.noHandler,
    suggestWhileTyping: Boolean = true,
    folding: Boolean = false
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
      changeHandler: ChangeHandler = changeHandler,
      suggestWhileTyping: Boolean = suggestWhileTyping,
      folding: Boolean = folding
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
    changeHandler,
    suggestWhileTyping,
    folding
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

  /**
    * While the editor is read-only, show an arrow in the gutter for each block of code: the lines
    * between two brackets, or the lines indented deeper than a line. The arrow, or ⌥⌘[ and ⌥⌘]
    * (Ctrl-Shift-[ and Ctrl-Shift-] outside macOS), closes and opens the block. `text` and
    * positions in it stay the same, and copying takes the hidden lines too.
    */
  def withFolding(): CodeEditor = copy(folding = true)
  def noFolding(): CodeEditor   = copy(folding = false)

  def withMarkers(m: Rx[Seq[LineMarker]]): CodeEditor = copy(markers = m)

  /**
    * Open the completion list after a pause while typing a word (the default), as Monaco does. The
    * language's [[LanguageSupport.suggestWhileTyping]] can turn it off too.
    */
  def withSuggestWhileTyping(): CodeEditor = copy(suggestWhileTyping = true)
  def noSuggestWhileTyping(): CodeEditor   = copy(suggestWhileTyping = false)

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
  private val markerEls                        = ArrayBuffer.empty[dom.Element]
  private var gutter: dom.HTMLElement          = null
  private var hoverCard: dom.HTMLElement       = null
  private var completionEl: dom.HTMLElement    = null
  private var docCard: dom.HTMLElement         = null
  private val doc                              = CodeLines()
  private val folds                            = CodeFolds(doc)
  private val rows                             = CodeRows(folds, wordWrap, () => newGutterRow())
  private val colorTimer                       = WindowTimer()
  private var currentLanguage: Language        = Language.plainText
  private var markerLines: ArrayBuffer[Int]    = ArrayBuffer.empty
  private var currentMarkers: Seq[LineMarker]  = Seq.empty
  private var showMarkerColumn                 = false
  private var escaped                          = false
  private var lastSynced: String               = null
  // Follows `readOnlyState`, a step ahead of the text area
  private var isReadOnly = false
  // The first line of the closed block whose badge the mouse button went down on
  private var pressedBadge = Option.empty[Int]
  // The text the current markers were set for; markers set for the new text need no shift
  private var markersText: String = null
  private val describedId         = nextDescribedId()
  private val completionId        = s"${describedId}-completion"
  private val geometry   = CodeGeometry(doc, folds, rows, () => overlay, () => fullText.value)
  private val completion = CodeCompletion(
    completionId,
    () => input,
    () => completionEl,
    () => support,
    () => readOnly,
    insideToken,
    (start, end, text, caret) => replace(start, end, text, caret),
    geometry.caretBox,
    () => suggestWhileTyping
  )

  private val hover = CodeHover(
    () => input,
    () => docCard,
    () => currentLanguage,
    () => fullText.value,
    geometry
  )

  private var subscriptions = List.empty[Cancelable]
  private val cleanups      = ArrayBuffer.empty[() => Unit]
  private lazy val keys     = KeyMatcher(keyBindings, macPlatform)

  // The find bar, made on first use
  private var find: CodeFind                     = null
  private var resizeObserver: dom.ResizeObserver = null
  // The editor's own undo history, made on mount
  private var history: EditHistory = null
  // What the next mount continues with, as when a Dock panel moves to another window
  private var lastView: Option[SavedView] = None
  // Where the view is scrolled to
  private var scrollPosition = ScrollPosition(0, 0, 0)
  // Restored again at each relayout until the user acts: a new window may load its styles late
  private var pendingScroll: Option[ScrollPosition] = None

  /**
    * The whole text. While blocks are closed, the text area has only the shown lines, and is the
    * only place where offsets differ.
    */
  private object fullText extends CodeText:
    override def value: String =
      if folds.nonEmpty then
        lastSynced
      else
        input.value

    override def selection: (Int, Int) = folds.docSelection(
      input.selectionStart,
      input.selectionEnd
    )

    override def select(start: Int, end: Int): Unit =
      revealBlocks(doc.lines.size.min(geometry.positionOf(start).line) - 1)
      input.setSelectionRange(folds.shownOffset(start), folds.shownOffset(end))

  override def beforeRender: Unit = field.mount()

  override def beforeUnmount: Unit =
    if input != null then
      lastView = Some(saveView())
    field.unmount()
    subscriptions.foreach(_.cancel)
    subscriptions = Nil
    cleanups.foreach(_())
    cleanups.clear()
    colorTimer.cancel()
    completion.close()
    hover.hide()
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
    history = null

  // Blocks open before the text area takes edits, so an edit always has the whole text
  private def followedReadOnly: Rx[Boolean] =
    if folding then
      readOnlyState.map { r =>
        setReadOnly(r)
        r
      }
    else
      readOnlyState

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
      div(cls -> "uni-code-probe", ariaHidden   -> "true"),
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
        fieldModifiers(placeholderText, label, Rx.const(false), Rx.const(false), followedReadOnly)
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
      geometry.positionOf(fullText.selection._1)

  /** The selected text, with the hidden lines of closed blocks in it, or an empty string */
  def selectedText: String =
    if input == null then
      ""
    else
      val (start, end) = fullText.selection
      fullText.value.substring(start, end)

  def focus(): Unit =
    if input != null then
      input.focus()

  /** Scroll to a 1-origin line, select it, and focus the editor. Opens the blocks that hide it. */
  def revealLine(line: Int): Unit =
    if input != null && doc.lines.nonEmpty then
      val i     = math.max(0, math.min(line - 1, doc.lines.size - 1))
      val start = geometry.offsetOfLine(i)
      input.focus()
      fullText.select(start, start + doc.lines(i).length)
      centerLine(i)

  /** Close every block of a read-only editor with [[withFolding]] */
  def foldAll(): Unit =
    if foldingActive then
      findAllBlocks()
      changeFolds(lineToKeep)(folds.closeAll())

  /** Open every closed block */
  def unfoldAll(): Unit =
    if foldingActive then
      changeFolds(lineToKeep)(folds.openAll())

  // ---- Setup ----

  // In the window the editor is in, which may be a detached Dock window
  private def focused: Boolean = input != null && (AnyRealm.activeElementOf(input) eq input)

  private def listen(target: dom.EventTarget, event: String)(f: dom.Event => Unit): Unit =
    val g: js.Function1[dom.Event, Unit] = f
    target.addEventListener(event, g)
    cleanups += (() => target.removeEventListener(event, g))

  private def setup(): Unit =
    history = EditHistory(
      input,
      (target, event) => f => listen(target, event)(f),
      lastView.map(_.history)
    )
    doc.clear()
    folds.clear()
    lastSynced = null
    scrollPosition = ScrollPosition(0, 0, 0)
    pendingScroll = None
    overlay.innerHTML = ""
    markerEls.clear()
    gutter.innerHTML = ""
    gutterInner = dom.document.createElement("div").asInstanceOf[dom.HTMLElement]
    gutterInner.className = "uni-code-gutter-inner"
    gutter.appendChild(gutterInner)
    rows.mount(
      input,
      overlay,
      gutterInner,
      root.querySelector(".uni-code-probe").asInstanceOf[dom.HTMLElement]
    )
    markerLines = ArrayBuffer.empty
    currentMarkers = Seq.empty
    showGutter()
    showFolding()
    subscriptions = List(
      language.run { l =>
        currentLanguage = l
        doc.setLanguage(l)
        completion.close()
        hover.hide()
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
          history.textChanged(t)
      ),
      markers.run(setMarkers)
    )
    // The text area is read-only while blocks are closed. If a script sends an input event anyway,
    // stop it before GatedText takes the shown lines for the text.
    val onStrayInput: js.Function1[dom.Event, Unit] =
      e =>
        if folds.nonEmpty && (e.target eq input) then
          e.stopImmediatePropagation()
          showText()
    root.addEventListener("input", onStrayInput, true)
    val editor = root
    cleanups += (() => editor.removeEventListener("input", onStrayInput, true))
    // Runs after GatedText's listener, which may have put a refused edit back
    listen(input, "input") { e =>
      sync(input.value)
      completion.onInput(e)
    }
    listen(input, "scroll")(_ => onScroll())
    // The list and the card are fixed to the viewport, so a page or ancestor scroll moves them too
    val onPageMove: js.Function1[dom.Event, Unit] = _ => onScroll()
    val win                                       = AnyRealm.windowOf(input)
    win.addEventListener("scroll", onPageMove, true)
    win.addEventListener("resize", onPageMove)
    cleanups += { () =>
      win.removeEventListener("scroll", onPageMove, true)
      win.removeEventListener("resize", onPageMove)
    }
    listen(input, "keydown")(e => onKeyDown(e.asInstanceOf[dom.KeyboardEvent]))
    listen(input, "focus") { _ =>
      // The find bar drops browser steps, so it comes first
      if find != null then
        find.textFocused()
      history.offerMenu()
      focusHandler.foreach(_())
      decorate()
    }
    // Every caret move: keys, clicks, and the app's setSelectionRange
    listen(AnyRealm.documentOf(input), "selectionchange") { _ =>
      if focused then
        decorate()
        if find != null then
          find.selectionChanged()
    }
    // Copying across a closed block takes its lines too
    listen(input, "copy") { e =>
      if folds.nonEmpty && selectedText.nonEmpty then
        e.preventDefault()
        e.asInstanceOf[dom.ClipboardEvent].clipboardData.setData("text/plain", selectedText)
    }
    listen(input, "dragstart") { e =>
      if folds.nonEmpty && selectedText.nonEmpty then
        e.asInstanceOf[dom.DragEvent].dataTransfer.setData("text/plain", selectedText)
    }
    listen(input, "keyup") { _ =>
      describeCursorLine()
      completion.followCaret()
    }
    listen(input, "click") { e =>
      // Not after a drag that only ends on the badge
      badgeAt(e)
        .filter(pressedBadge.contains(_))
        .foreach(line => changeFolds(line)(folds.open(line)))
      describeCursorLine()
      completion.followCaret()
    }
    listen(input, "blur") { _ =>
      hideHover()
      completion.close()
      decorate()
    }
    listen(input, "mousemove") { e =>
      hover.onPointerMove(e.asInstanceOf[dom.MouseEvent])
      input.style.cursor =
        if badgeAt(e).nonEmpty then
          "pointer"
        else
          ""
    }
    listen(input, "mouseleave")(_ => hover.scheduleHide())
    listen(input, "mousedown") { e =>
      pressedBadge = badgeAt(e)
      hover.hide()
      completion.pointerDown()
    }
    Seq("wheel", "pointerdown", "keydown").foreach(listen(root, _)(_ => pendingScroll = None))
    // Keep focus in the text while the pointer picks an item
    listen(completionEl, "mousedown")(_.preventDefault())
    listen(completionEl, "click")(completion.onClick)
    listen(docCard, "mouseenter")(_ => hover.clearHideTimer())
    listen(docCard, "mouseleave")(_ => hover.scheduleHide())
    // Keep focus in the text, so key bindings still work after a marker click
    listen(gutter, "mousedown")(_.preventDefault())
    listen(gutter, "click")(onGutterClick)
    listen(gutter, "mouseover")(onGutterHover)
    listen(gutter, "mouseout")(_ => hideHover())
    // Changing the size of the text area while it is observed raises an error on the page, so auto
    // height and the find bar's space wait for the next frame
    def onResize(): Unit =
      if root != null then
        relayout()
    val ro = AnyRealm.resizeObserver(
      input,
      (_, _) =>
        if autoHeight.isEmpty then
          onResize()
        win.requestAnimationFrame { _ =>
          if autoHeight.nonEmpty then
            onResize()
          if find != null then
            find.resized()
        }
    )
    resizeObserver = ro
    ro.observe(input)
    rows.fontProbes.foreach(ro.observe(_))
    cleanups += (() => ro.disconnect())
    sync(input.value)
    lastView.foreach(restoreView)
    lastView = None

  end setup

  // The text area may have left the page already, where it has no scroll position
  private def saveView(): SavedView = SavedView(
    fullText.value,
    history.saved,
    fullText.selection,
    pendingScroll.getOrElse(scrollPosition),
    Option(find).map(_.saved),
    folds.closedBlocks
  )

  private def restoreView(v: SavedView): Unit =
    val sameText = v.text == fullText.value
    if sameText then
      if foldingActive then
        changeFolds(0)(folds.restore(v.closedBlocks))
      input.setSelectionRange(folds.shownOffset(v.selection._1), folds.shownOffset(v.selection._2))
      pendingScroll = Some(v.scroll)
      restoreScroll()
    v.find
      .foreach { f =>
        makeFind()
        find.restore(f, sameText)
      }

  /** Put the line that was at the top back there: rows may wrap differently in the new place */
  private def restoreScroll(): Unit = pendingScroll.foreach { p =>
    input.scrollTop = geometry.top(p.line) + math.min(p.offset, geometry.height(p.line) - 1)
    input.scrollLeft = p.left
    syncScroll()
  }

  // ---- Text to overlay ----

  /** Redraw the lines that differ from `t` */
  private def sync(newText: String): Unit =
    // The line ends that the text area has, whose offsets count
    val t =
      if newText.indexOf('\r') >= 0 then
        newText.replace("\r\n", "\n").replace('\r', '\n')
      else
        newText
    // Typing reaches here twice: through `text` and through the input event
    if overlay == null || t == lastSynced then
      return
    lastSynced = t
    pendingScroll = None
    val oldLen = doc.lines.size
    doc
      .update(t)
      .foreach { c =>
        gutter
          .style
          .setProperty("--uni-code-digits", math.max(2, doc.lines.size.toString.length).toString)
        val colored   = doc.tokenizeChanged(c.added)
        val hadClosed = folds.nonEmpty
        val shown     = folds.textChanged(c)
        if foldingActive then
          // The app's text went into the text area as a whole
          showText()
        rows.change(shown)
        // `change` drew the new lines
        repaint(colored.start until math.min(colored.end, c.at))
        repaint(math.max(colored.start, c.at + c.added) until colored.end)
        if hadClosed then
          // Blocks that opened leave no badge
          rows.repaint(rows.firstLine until rows.endLine)
        // The first text of a mounted editor is where the app's marker lines point already
        if markerLines.nonEmpty && oldLen > 0 && markersText != newText then
          shiftMarkers(c.at, c.removed, c.added)
        layout()
        markGutter()
        decorate()
        if find != null then
          find.textChanged(c)
        colorRest()
      }

  end sync

  private def retokenizeAll(): Unit =
    if overlay != null && doc.lines.nonEmpty then
      repaint(doc.tokenizeChanged(doc.lines.size))
      layout()
      decorate()
      colorRest()

  /** Color the lines after the first slice between other events */
  private def colorRest(): Unit =
    colorTimer.cancel()
    if doc.pending then
      colorTimer.start(input, 0) {
        if root != null then
          repaint(doc.tokenizeSlice())
          if !doc.pending then
            decorate()
          colorRest()
      }
    else
      findBlocks()

  /** Draw lines of the text again that have elements */
  private def repaint(lines: Range): Unit = rows.repaint(folds.shownLines(lines))

  // ---- Layout ----

  private def syncScroll(): Unit =
    if input != null then
      val line = rows.lineAt(input.scrollTop)
      scrollPosition = ScrollPosition(
        folds.docLine(line),
        input.scrollTop - rows.top(line),
        input.scrollLeft
      )
      overlay.style.transform = s"translate(${-input.scrollLeft}px, ${-input.scrollTop}px)"
      decorations.style.transform = overlay.style.transform
      // The line highlight spans the visible width at any horizontal scroll
      currentLineEl.style.left = s"${input.scrollLeft}px"
      gutterInner.style.transform = s"translateY(${-input.scrollTop}px)"
      if rows.render() then
        markGutter()
        decorate()

  /** Scroll line `i` to the middle of the view */
  private def centerLine(i: Int): Unit =
    pendingScroll = None
    input.scrollTop = math.max(0.0, geometry.top(i) - (input.clientHeight - geometry.height(i)) / 2)
    syncScroll()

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

  private def relayout(): Unit =
    rows.resized()
    layout()
    restoreScroll()
    decorate()

  // ---- Gutter and markers ----

  private def gutterVisible: Boolean = lineNumbers || showMarkerColumn || foldingActive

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
    if folding then
      val slot = doc.createElement("span").asInstanceOf[dom.HTMLElement]
      slot.className = "uni-code-fold-slot"
      row.appendChild(slot)
    row

  private def newMarkerSlot(): dom.HTMLElement =
    val slot = dom.document.createElement("span").asInstanceOf[dom.HTMLElement]
    slot.className = "uni-code-marker-slot"
    slot

  private def showGutter(): Unit =
    gutter.style.display =
      if gutterVisible then
        ""
      else
        "none"

  private def setMarkers(m: Seq[LineMarker]): Unit =
    if m != currentMarkers then
      currentMarkers = m
      markersText = text.get
      markerLines = ArrayBuffer.from(m.map(_.line - 1))
      // The marker column appears with the first marker and then stays, so the text doesn't shift
      if m.nonEmpty && !showMarkerColumn then
        showMarkerColumn = true
        rows.gutterRows.foreach(row => row.insertBefore(newMarkerSlot(), row.firstChild))
      if root != null then
        showGutter()
        markGutter()
        layout()

  private def shiftMarkers(p: Int, removed: Int, added: Int): Unit =
    for i <- markerLines.indices do
      val l = markerLines(i)
      if l >= p + removed then
        markerLines(i) = l + added - removed
      else if l >= p then
        markerLines(i) = p + math.max(0, math.min(l - p, added - 1))

  /** Put what belongs to single lines on the gutter rows near the view */
  private def markGutter(): Unit =
    placeMarkers()
    if folding then
      placeFolds()

  /** Put the markers on the gutter rows near the view */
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
          Option
            .when(folds.isShown(line))(folds.shownLine(line))
            .flatMap(rows.gutterRow)
            .filter(_ => placed.add(line))
            .foreach { row =>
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
              row.firstElementChild.appendChild(mk)
              markerEls += mk
            }
        }

  end placeMarkers

  private def markerIndexAt(e: dom.Event): Option[Int] =
    e.target match
      case AnyRealm.Element(el) if el.classList.contains("uni-code-marker") =>
        el.getAttribute("data-index").toIntOption.filter(_ < currentMarkers.size)
      case _ =>
        None

  private def onGutterClick(e: dom.Event): Unit =
    markerIndexAt(e).foreach { i =>
      if currentMarkers(i).clickable then
        markerClickHandler.foreach(_(i))
    }
    e.target match
      case AnyRealm.Element(el) if el.hasAttribute("data-fold") =>
        val i = rows.gutterRows.indexWhere(_ eq el.parentNode)
        if i >= 0 then
          val line = folds.docLine(rows.firstLine + i)
          toggleFold(line)
          // The fold keys go on with this block
          if input.selectionStart == input.selectionEnd then
            val end = folds.shownOffset(geometry.offsetOfLine(line) + doc.lines(line).length)
            input.setSelectionRange(end, end)
          input.asInstanceOf[js.Dynamic].focus(js.Dynamic.literal(preventScroll = true))
          describeCursorLine()
      case _ =>
        ()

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

  // ---- Folding ----

  private def foldingActive: Boolean = folding && isReadOnly && root != null

  private def showFolding(): Unit =
    if foldingActive then
      root.setAttribute("data-folding", "true")
    else
      root.removeAttribute("data-folding")

  private def setReadOnly(r: Boolean): Unit =
    val changed = r != isReadOnly
    if changed && root != null then
      if !r then
        if folds.nonEmpty then
          unfoldAll()
        folds.clear()
      isReadOnly = r
      showFolding()
      showGutter()
      if r then
        findBlocks()
      markGutter()
    isReadOnly = r

  /** Put the shown lines into the text area */
  private def showText(): Unit =
    val t =
      if folds.nonEmpty then
        folds.text
      else
        lastSynced
    if input.value != t then
      input.value = t

  /** Find the blocks once every line has its tokens */
  private def findBlocks(): Unit =
    if foldingActive && !doc.pending && doc.lines.nonEmpty then
      changeFolds(scrollPosition.line)(folds.findBlocks(currentLanguage))
      markGutter()

  /** Find the blocks now, for a command that can't wait for the slices of a long text */
  private def findAllBlocks(): Unit =
    if doc.pending then
      colorTimer.cancel()
      repaint(doc.tokenizeThrough(doc.lines.size - 1))
      findBlocks()

  /**
    * Close or open blocks, and show the lines that are left with the same text selected. `line`
    * stays where it is on the screen.
    */
  private def changeFolds(line: Int)(change: => Option[CodeFolds.ShownChange]): Unit =
    val before     = geometry.top(line) - input.scrollTop
    val left       = input.scrollLeft
    val (from, to) = fullText.selection
    val direction  = input.asInstanceOf[js.Dynamic].selectionDirection.asInstanceOf[String]
    change.foreach { c =>
      hover.hide()
      input.value = folds.text
      history.menuLost()
      input
        .asInstanceOf[js.Dynamic]
        .setSelectionRange(folds.shownOffset(from), folds.shownOffset(to), direction)
      rows.change(c)
      // The badges of lines that stay
      rows.repaint(rows.firstLine until rows.endLine)
      layout()
      input.scrollTop = geometry.top(line) - before
      input.scrollLeft = left
      syncScroll()
      markGutter()
      decorate()
      describeCursorLine()
      if find != null then
        find.redraw()
    }

  /** The cursor line, or the first line in view when the cursor isn't in view */
  private def lineToKeep: Int =
    val line = cursorLineIndex
    val top  = geometry.top(line) - input.scrollTop
    if top >= 0 && top < input.clientHeight then
      line
    else
      scrollPosition.line

  private def toggleFold(line: Int): Unit =
    changeFolds(line)(
      if folds.isClosed(line) then
        folds.open(line)
      else
        folds.close(line)
    )

  /** Open the blocks that hide `line` */
  private def revealBlocks(line: Int): Unit =
    if !folds.isShown(line) then
      changeFolds(line)(folds.reveal(line))

  /**
    * Alt-Mod-[ and Alt-Mod-] on macOS, and Ctrl-Shift-[ and Ctrl-Shift-] elsewhere, close and open
    * the block at the cursor. With Shift, or Alt elsewhere, they close and open all blocks.
    */
  private def foldKey(e: dom.KeyboardEvent): Boolean =
    val closes = e.code == "BracketLeft"
    val held   =
      if macPlatform then
        e.metaKey && e.altKey && !e.ctrlKey
      else
        e.ctrlKey && e.shiftKey && !e.metaKey
    val all =
      if macPlatform then
        e.shiftKey
      else
        e.altKey
    if !foldingActive || !held || !(closes || e.code == "BracketRight") then
      false
    else
      if all then
        if closes then
          foldAll()
        else
          unfoldAll()
      else
        findAllBlocks()
        val line = cursorLineIndex
        if closes then
          folds.nextToClose(line).foreach(l => changeFolds(l)(folds.close(l)))
        else
          changeFolds(line)(folds.open(line))
      revealCaret()
      true

  /** Show the arrows of the blocks near the view, and the line numbers after closed ones */
  private def placeFolds(): Unit =
    for i <- rows.firstLine until rows.endLine do
      rows
        .gutterRow(i)
        .foreach { row =>
          val line  = folds.docLine(i)
          val slot  = row.lastElementChild
          val state =
            if folds.blockAt(line).isEmpty then
              null
            else if folds.isClosed(line) then
              "closed"
            else
              "open"
          if slot.getAttribute("data-fold") != state then
            if state == null then
              slot.removeAttribute("data-fold")
            else
              slot.setAttribute("data-fold", state)
          if i > 0 && folds.docLine(i - 1) != line - 1 then
            row.style.setProperty("counter-set", s"uni-code-line ${line + 1}")
          else
            row.style.removeProperty("counter-set")
        }

  /** The line of the closed block whose badge is under the pointer */
  private def badgeAt(e: dom.Event): Option[Int] =
    if !folds.nonEmpty then
      None
    else
      val p = e.asInstanceOf[dom.MouseEvent]
      val i = geometry.shownLineAt(p.clientY)
      rows
        .lineEl(i)
        .flatMap(el => Option(el.querySelector(".uni-code-fold-badge")))
        .map(_.getBoundingClientRect())
        .filter(r =>
          p.clientX >= r.left && p.clientX < r.right && p.clientY >= r.top && p.clientY < r.bottom
        )
        .map(_ => folds.docLine(i))

  // ---- Keys and editing helpers ----

  private def readOnly: Boolean = input.readOnly

  private def onKeyDown(e: dom.KeyboardEvent): Unit =
    completion.keyDown(e)
    if Keyboard.isComposing(e) then
      return
    val docsWereOpen = hover.isOpen
    hover.hide()
    val plainEsc = e.key == "Escape" && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey
    if completion.key(e) || (docsWereOpen && plainEsc) then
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
        completion.followCaret()
      case Some(Left(_)) =>
        e.preventDefault()
      case None =>
        val wasEscaped = escaped
        escaped = e.key == "Escape"
        hideHover()
        if findKey(e) || foldKey(e) || markerKey(e) ||
          (!readOnly && (history.key(e, macPlatform) || edit(e, wasEscaped)))
        then
          e.preventDefault()
        else if !readOnly && (support ne LanguageSupport.empty) && CodeCompletion.isShortcut(e) then
          e.preventDefault()
          escaped = false
          completion.request()

  end onKeyDown

  private def makeFind(): Unit =
    find = CodeFind(
      root,
      input,
      overlay,
      decorations,
      doc.lines,
      fullText,
      folds,
      rows,
      geometry,
      (start, end, s, caret) => replace(start, end, s, caret),
      revealCaret,
      relayout,
      macPlatform
    )
    resizeObserver.observe(find.bar)

  /** Mod-F opens the find bar, and Alt-Mod-F or Ctrl-H its replace row; Esc closes it */
  private def findKey(e: dom.KeyboardEvent): Boolean =
    val replaceKey = CodeFind.isReplaceKey(e, macPlatform)
    if replaceKey || CodeFind.isFindKey(e, macPlatform) then
      if find == null then
        makeFind()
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
      val sorted = markerLines.zipWithIndex.filter(_._1 < doc.lines.size).sortBy(_._1)
      val target =
        if e.shiftKey then
          sorted.reverse.find(_._1 < line).orElse(sorted.lastOption)
        else
          sorted.find(_._1 > line).orElse(sorted.headOption)
      target.foreach { (l, index) =>
        val start = geometry.offsetOfLine(l)
        fullText.select(start, start)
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
    var off = fullText.selection._1
    var i   = 0
    while i < doc.lines.size - 1 && off > doc.lines(i).length do
      off -= doc.lines(i).length + 1
      i += 1
    i

  // Puts the cursor line's marker message, and how many lines are hidden after it, where the text
  // field's aria-describedby points
  private def describeCursorLine(): Unit =
    if root != null then
      val msg =
        if markerLines.isEmpty && !folds.nonEmpty then
          ""
        else
          val line   = cursorLineIndex
          val marker = markerOnLine(line).map(currentMarkers(_).message).filter(_.nonEmpty)
          val hidden = Option
            .when(folds.isClosed(line))(folds.blockAt(line))
            .flatten
            .map(b => s"Folded, ${b.end - b.line} lines hidden")
          (marker ++ hidden).mkString(". ")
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
      case "/" if (e.metaKey || e.ctrlKey) && !e.altKey =>
        toggleComment(start, end)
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
    val pairs = currentLanguage.closingPairs
    tokensOf(cursorLineIndex)
    AutoIndent.closingIndent(input.value, caret, close, doc.lines, doc.tokens, pairs) match
      case Some((from, to, indent)) =>
        replace(from, to, s"${indent}${close}", from + indent.length + 1)
        true
      case None =>
        false

  /** The tokens of a line, colored now if its slice hasn't come yet */
  private def tokensOf(line: Int): IndexedSeq[Token] =
    repaint(doc.tokenizeThrough(line))
    doc.tokens.lift(line).getOrElse(IndexedSeq.empty)

  /** True when the character before `offset` belongs to a token of `kind` */
  private def insideToken(offset: Int, kind: TokenKind): Boolean =
    val pos = geometry.positionOf(offset)
    val i   = pos.line - 1
    val col = pos.column - 1
    tokensOf(i).exists(t => t.kind == kind && t.start < col && col <= t.end)

  /** True when `offset` is just before the closing quote of a string token */
  private def atStringEnd(offset: Int): Boolean =
    val pos = geometry.positionOf(offset)
    val i   = pos.line - 1
    val col = pos.column - 1
    tokensOf(i).exists(t => t.kind == TokenKind.String && t.start < col && t.end == col + 1)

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

  /** Comment the lines of `[start, end)` out or back in; false when the language has no comments */
  private def toggleComment(start: Int, end: Int): Boolean =
    val (from, to) = lineRange(start, end)
    val firstLine  = geometry.positionOf(from).line - 1
    val endLine    = geometry.positionOf(to).line
    repaint(doc.tokenizeThrough(endLine - 1))
    def embeddedAt(line: Int): Option[Language] = currentLanguage
      .tokenizer
      .embeddedLanguage(doc.startState(line))
    val embedded = embeddedAt(firstLine)
    val lang     = embedded.getOrElse(currentLanguage)
    (lang.lineComment, lang.blockComment) match
      case _ if embedded.nonEmpty && embeddedAt(endLine).isEmpty =>
        // The lines include the end of a script or style, which no comment can hold
        true
      case (Some(prefix), _) =>
        toggleLineComment(start, end, prefix)
        true
      case (None, Some(comment)) =>
        BlockCommentToggle
          .toggle(input.value, (start, end), from, to, comment)(i =>
            insideToken(i + 1, TokenKind.Comment)
          )
          .foreach(b => replace(b.start, b.end, b.text, b.selection._1, b.selection._2))
        true
      case _ =>
        false

  private def toggleLineComment(start: Int, end: Int, prefix: String): Unit =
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
    val line = cursorLineIndex
    val top  = geometry.top(line)
    if top < input.scrollTop || top + geometry.height(line) > input.scrollTop + input.clientHeight
    then
      centerLine(line)

  // ---- Cursor line and bracket highlights ----

  /** Show the cursor line and matching brackets of a focused editor with a collapsed caret */
  private def decorate(): Unit =
    if input != null && doc.lines.nonEmpty then
      val active = focused && input.selectionStart == input.selectionEnd
      val caret  = folds.docOffset(input.selectionStart)
      // The caret's line and column, from the line lengths without copying the text
      var line = 0
      var col  = caret
      while active && line < doc.lines.size - 1 && col > doc.lines(line).length do
        col -= doc.lines(line).length + 1
        line += 1
      val pair =
        if active then
          BracketMatch.find(doc.lines, doc.tokens, line, col, currentLanguage.closingPairs)
        else
          None
      // Read every box before writing styles, for one layout pass
      val lineBox =
        if active then
          Some((geometry.top(line), geometry.height(line)))
        else
          None
      val base       = overlay.getBoundingClientRect()
      val bracketBox = pair
        .toSeq
        .flatMap(p => Seq(p._1, p._2))
        .map((l, c) => geometry.charBoxAt(l, c))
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
    * Replace `[start, end)` with `s` as one step of the editor's undo history, then select
    * `[caret, caretEnd)`
    */
  private def replace(start: Int, end: Int, s: String, caret: Int, caretEnd: Int = -1): Unit =
    val ce =
      if caretEnd < 0 then
        caret
      else
        caretEnd
    history.replace(start, end, s, (caret, ce))

  private def onScroll(): Unit =
    syncScroll()
    if find != null then
      find.redraw()
    hover.hide()
    completion.moved()

  private def support: LanguageSupport = currentLanguage.support

end CodeEditor

/** What a [[CodeEditor]] keeps while it isn't mounted */
private case class SavedView(
    text: String,
    history: EditHistory.Saved,
    selection: (Int, Int),
    scroll: ScrollPosition,
    find: Option[CodeFind.Saved],
    closedBlocks: Seq[CodeBlock]
)

/** The text of a [[CodeEditor]] and its selection, in offsets of the whole text */
private[ui] trait CodeText:
  def value: String
  def selection: (Int, Int)

  /** Select `[start, end)`, and open the closed blocks that hide its start */
  def select(start: Int, end: Int): Unit

/** The line at the top of the view, the pixels of it above the view, and the sideways scroll */
private case class ScrollPosition(line: Int, offset: Double, left: Double)

// ⌘ is the Mod key on macOS, Ctrl elsewhere
private lazy val macPlatform: Boolean =
  val platform = dom.window.navigator.platform
  platform != null && platform.toUpperCase.contains("MAC")

private var describedIds = 0

private[ui] def isWordChar(c: Char): Boolean = c.isLetterOrDigit || c == '_'

/** The start of the word that ends at `caret` */
private[ui] def wordStart(v: String, caret: Int): Int =
  var i = caret
  while i > 0 && isWordChar(v.charAt(i - 1)) do
    i -= 1
  i

private def nextDescribedId(): String =
  describedIds += 1
  s"uni-code-described-${describedIds}"
