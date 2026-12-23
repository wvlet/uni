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
package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.cli.DisplayWidth
import wvlet.uni.cli.term.*
import wvlet.uni.rx.Cancelable

import scala.collection.mutable
import scala.scalajs.js

/**
  * Configuration of a [[TerminalView]]
  */
case class TerminalViewConfig(
    theme: TerminalTheme = TerminalTheme.uniDark,
    fontFamily: String = "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
    fontSize: Double = 13,
    lineHeight: Double = 1.25,
    padding: Int = 4,
    macOptionIsMeta: Boolean = false,
    linkSchemes: Set[String] = TerminalLink.defaultSchemes,
    urlDetection: Boolean = true
):
  def withTheme(theme: TerminalTheme): TerminalViewConfig    = copy(theme = theme)
  def withFontFamily(fontFamily: String): TerminalViewConfig = copy(fontFamily = fontFamily)
  def withFontSize(fontSize: Double): TerminalViewConfig     = copy(fontSize = fontSize)
  def withLineHeight(lineHeight: Double): TerminalViewConfig = copy(lineHeight = lineHeight)
  def withPadding(padding: Int): TerminalViewConfig          = copy(padding = padding)

  /**
    * On macOS, send Option+key as Meta+key (ESC + key, for readline word movement) instead of the
    * character Option types. Off by default, so layouts that type `@`, `[`, or `|` with Option
    * work.
    */
  def withMacOptionIsMeta(enabled: Boolean): TerminalViewConfig = copy(macOptionIsMeta = enabled)

  /**
    * The URI schemes of OSC 8 hyperlinks the view opens (default: `http`, `https`, `mailto`). Links
    * with other schemes show as plain text.
    */
  def withLinkSchemes(schemes: String*): TerminalViewConfig = copy(linkSchemes =
    schemes.map(_.toLowerCase).toSet
  )

  /**
    * Show OSC 8 hyperlinks as plain text
    */
  def noLinks(): TerminalViewConfig = copy(linkSchemes = Set.empty)

  /**
    * Make plain `http` and `https` URLs in the output clickable, like OSC 8 links (on by default).
    * They also need their scheme in [[linkSchemes]].
    */
  def withUrlDetection(enabled: Boolean): TerminalViewConfig = copy(urlDetection = enabled)

  /**
    * Show plain URLs in the output as text; OSC 8 links still open
    */
  def noUrlDetection(): TerminalViewConfig = withUrlDetection(false)

end TerminalViewConfig

/**
  * Draws a [[TerminalEmulator]] in the DOM and sends keyboard, paste, and mouse input to it.
  *
  * Each row is an element of styled text runs, and only rows that changed are redrawn, at most once
  * per animation frame. Lines in the scrollback stay in the DOM above the screen, so the pane
  * scrolls, selects, and copies like ordinary text. Keyboard input goes through a hidden textarea,
  * so IME composition works. The view fits the terminal to its own size: give it a height (it fills
  * its container) and register [[onResize]] to tell the program.
  *
  * OSC 8 hyperlinks whose scheme is in [[TerminalViewConfig.linkSchemes]] open with Cmd+click on
  * macOS and Ctrl+click elsewhere; see [[onLinkClick]]. Plain `http` and `https` URLs in the output
  * open the same way, including URLs that wrap across rows (see
  * [[TerminalViewConfig.withUrlDetection]]).
  *
  * A text selection stays on its text while rows redraw, scroll, or rewrap on a resize, and comes
  * back when a program leaves the alternate screen, unless the user clicked or typed in between.
  * While the user drags a selection, only the rows at its two ends wait and redraw on mouseup.
  *
  * With shell integration (OSC 133), each prompt gets a marker in the left padding: dim while its
  * command runs, green when it succeeded, and red when it failed. Cmd+Up/Down (Ctrl+Shift+Up/Down
  * elsewhere) scroll to the previous or next prompt.
  *
  * {{{
  *   val term = TerminalEmulator()
  *   val view = TerminalView(term)
  *   view.onResize((cols, rows) => pty.resize(cols, rows))
  *   PtyProcess.connect(term, pty)
  *   div(styleAttr -> "height: 400px", view)
  * }}}
  */
class TerminalView(
    val terminal: TerminalEmulator,
    config: TerminalViewConfig = TerminalViewConfig()
) extends RxElement:
  import TerminalView.*

  private val resizeListeners                     = mutable.ArrayBuffer.empty[(Int, Int) => Unit]
  private var linkHandler: Option[String => Unit] = None
  private var theme: TerminalTheme                = config.theme

  // Programs ask for the colors to pick a light or dark theme
  private def reportTheme(): Unit = terminal.setDefaultColors(theme.foreground, theme.background)
  reportTheme()

  private var container: dom.HTMLElement = null
  // Scrollback rows, hidden while the alternate screen shows, then the screen rows
  private var scrollbackEl: dom.HTMLElement = null
  private var screenEl: dom.HTMLElement     = null
  private var input: dom.html.TextArea      = null
  private var cellWidth                     = 8.0
  private var cellHeight                    = 16.0

  // The window the view is in, such as one a Dock panel is detached into
  private var win: dom.Window       = dom.window
  private var doc: dom.HTMLDocument = dom.document

  // Rendering state
  private val screenRows         = mutable.ArrayBuffer.empty[dom.HTMLElement]
  private var scrollbackRows     = 0
  private var renderedGeneration = -1L
  private var renderedScrollback = -1L
  private var renderedTotal      = 0L
  private var renderedMarks      = -1L
  private var cursorRowDrawn     = -1
  private var frame              = Option.empty[Int]
  private var focused            = false
  private var composing          = false
  private var mouseButton        = MouseButton.None
  private var selecting          = false
  private var fitPending         = false
  private var renderedAlternate  = false
  private var renderedNumbering  = -1L

  // While the user drags a selection: rows that scrolled off but stay above the screen's rows, so
  // their nodes survive, and rows whose redraw waits because an end of the selection is in them
  private val scrolledOff                     = mutable.ArrayBuffer.empty[dom.HTMLElement]
  private val stale                           = mutable.ArrayBuffer.empty[dom.HTMLElement]
  private var pressedRow: Option[dom.Element] = None
  // Where the pane was scrolled at the press, when it was following the output
  private var followingFrom = Option.empty[Double]
  // The normal screen's selection, during a resize or while the alternate screen shows
  private var marked   = Option.empty[(HistoryMark, HistoryMark)]
  private val cleanups = mutable.ArrayBuffer.empty[() => Unit]

  /**
    * Register a callback for size changes, in cells. Pass the size to the program, for example with
    * [[PtyProcess.resize]].
    */
  def onResize(listener: (Int, Int) => Unit): Cancelable =
    resizeListeners += listener
    Cancelable(() => resizeListeners -= listener)

  /**
    * Open OSC 8 hyperlinks with this handler instead of `window.open`. It runs on Cmd+click (macOS)
    * or Ctrl+click, and receives only URIs whose scheme is in [[TerminalViewConfig.linkSchemes]].
    * In Electron, pass the URI to the main process and open it with `shell.openExternal`.
    */
  def onLinkClick(handler: String => Unit): TerminalView =
    linkHandler = Some(handler)
    this

  /**
    * The current theme
    */
  def currentTheme: TerminalTheme = theme

  /**
    * Switch the theme, for example to follow the app's light or dark mode. Cells refer to the
    * theme's colors through CSS variables, so the switch redraws no rows.
    */
  def setTheme(newTheme: TerminalTheme): Unit =
    theme = newTheme
    reportTheme()
    if container != null then
      newTheme.cssVariables.foreach((name, value) => container.style.setProperty(name, value))

  /**
    * Move keyboard focus to the terminal
    */
  def focus(): Unit =
    if input != null then
      input.focus()

  /**
    * Scroll to the nearest shell prompt (OSC 133) above the top of the pane. Returns false when
    * there is none.
    */
  def scrollToPreviousPrompt(): Boolean =
    if container == null then
      false
    else
      promptTargets.reverse.find(_ < container.scrollTop - 1) match
        case Some(top) =>
          container.scrollTop = top
          true
        case None =>
          false

  /**
    * Scroll to the nearest shell prompt (OSC 133) below the top of the pane, or to the bottom after
    * the last one. Returns false when the pane is already at the bottom.
    */
  def scrollToNextPrompt(): Boolean =
    if container == null then
      false
    else
      val before = container.scrollTop
      promptTargets.find(_ > before + 1) match
        case Some(top) =>
          container.scrollTop = top
        case None =>
          scrollToBottom()
      container.scrollTop != before

  // Where to scroll to show each visible prompt row at the top, in order
  private def promptTargets: Seq[Double] =
    if container == null then
      Seq.empty
    else
      val rows = container.querySelectorAll(".uni-term-prompt")
      (0 until rows.length).flatMap { i =>
        val el = rows(i).asInstanceOf[dom.HTMLElement]
        // offsetParent is null for rows of the hidden scrollback
        if el.offsetParent == null then
          None
        else
          Some(math.max(0.0, el.offsetTop - config.padding))
      }

  override def render: RxElement =
    import all.*
    // Focusable, so keys typed after selecting text reach the pane's keydown handler
    div(cls -> "uni-terminal", tabindex -> "-1", styleAttr -> containerStyle)

  private def containerStyle: String =
    val vars = theme.cssVariables.map((name, value) => s"${name}: ${value};").mkString(" ")
    s"${vars} position: relative; height: 100%; width: 100%; box-sizing: border-box; overflow-y: auto; overflow-x: hidden; " +
      // Keep the width when the scrollbar appears, so the first scrolled line does not resize
      // the terminal (a resize rewraps every row and clears the selection)
      "scrollbar-gutter: stable; " +
      s"padding: ${config.padding}px; background: var(--uni-term-bg); color: var(--uni-term-fg); " +
      s"font-family: ${config.fontFamily}; font-size: ${config.fontSize}px; " +
      s"line-height: ${config.lineHeight}; cursor: text; outline: none;"

  override def onMount(node: Any): Unit =
    node match
      case AnyRealm.HTMLElement(el) =>
        container = el
        setup()
      case _ =>
        ()

  override def beforeUnmount: Unit =
    cleanups.foreach(_())
    cleanups.clear()
    frame.foreach(win.cancelAnimationFrame)
    frame = None
    dropMarks()
    selecting = false
    container = null

  private def listen(
      target: dom.EventTarget,
      event: String,
      f: js.Function1[dom.Event, Unit]
  ): Unit =
    target.addEventListener(event, f)
    cleanups += (() => target.removeEventListener(event, f))

  private def setup(): Unit =
    doc = AnyRealm.documentOf(container)
    win = AnyRealm.windowOf(container)
    // A remounted view draws everything again
    screenRows.clear()
    scrolledOff.clear()
    stale.clear()
    scrollbackRows = 0
    renderedAlternate = terminal.screen.isAlternate
    renderedGeneration = -1L
    renderedScrollback = -1L
    renderedMarks = -1L
    cursorRowDrawn = -1
    // Selection color for text in the pane
    val style = doc.createElement("style")
    style.textContent =
      // Drawn block and line characters show the font glyph while selected
      ".uni-terminal ::selection { background: var(--uni-term-selection); -webkit-text-fill-color: currentColor; }" +
        ".uni-terminal .uni-term-row { white-space: pre; overflow: hidden; }" +
        // Shell integration: a marker for each prompt in the left padding
        ".uni-terminal .uni-term-prompt { position: relative; overflow: visible; }" +
        s".uni-terminal .uni-term-prompt::before { content: ''; position: absolute; left: ${-config
            .padding}px; width: ${math.max(
            1,
            config.padding / 2
          )}px; top: 15%; bottom: 15%; border-radius: 1px; background: var(--uni-term-8); opacity: 0.6; }" +
        ".uni-terminal .uni-term-ok::before { background: var(--uni-term-2); opacity: 0.8; }" +
        ".uni-terminal .uni-term-failed::before { background: var(--uni-term-1); opacity: 1; }" +
        ".uni-terminal .uni-term-link { text-decoration: underline dotted; text-underline-offset: 2px; }" +
        ".uni-terminal.uni-term-link-mod .uni-term-link:hover { text-decoration-style: solid; cursor: pointer; }"
    container.appendChild(style)

    scrollbackEl = doc.createElement("div").asInstanceOf[dom.HTMLElement]
    scrollbackEl.className = "uni-term-scrollback"
    container.appendChild(scrollbackEl)
    screenEl = doc.createElement("div").asInstanceOf[dom.HTMLElement]
    screenEl.className = "uni-term-screen"
    container.appendChild(screenEl)

    input = doc.createElement("textarea").asInstanceOf[dom.html.TextArea]
    input.className = "uni-term-input"
    input.setAttribute("aria-label", "Terminal input")
    input.setAttribute("autocapitalize", "off")
    input.setAttribute("autocomplete", "off")
    input.setAttribute("autocorrect", "off")
    input.setAttribute("spellcheck", "false")
    input.style.cssText =
      "position: absolute; left: 0; top: 0; width: 1px; height: 1px; padding: 0; border: 0; " +
        "opacity: 0; resize: none; overflow: hidden; white-space: nowrap; z-index: -1;"
    container.appendChild(input)

    measure()
    installInput()
    installMouse()

    val changed = terminal.onChange(() => scheduleRender())
    cleanups += (() => changed.cancel)
    val resizing = terminal.onBeforeResize(() => markSelection())
    cleanups += (() => resizing.cancel)

    // From the container's window, such as a detached Dock window
    val observer = AnyRealm
      .construct(container, "ResizeObserver", js.Any.fromFunction2((_: js.Any, _: js.Any) => fit()))
      .asInstanceOf[ResizeObserver]
    observer.observe(container)
    cleanups += (() => observer.disconnect())
    // Measure again once web fonts finish loading
    val fonts = doc.asInstanceOf[js.Dynamic].fonts
    if !js.isUndefined(fonts) then
      fonts
        .ready
        .`then`((_: js.Any) =>
          if container != null then
            measure()
            fit()
        )
    fit()
    renderNow()

  end setup

  private def measure(): Unit =
    val probe = doc.createElement("span").asInstanceOf[dom.HTMLElement]
    probe.style.cssText = "position: absolute; visibility: hidden; white-space: pre;"
    probe.textContent = "W" * 32
    container.appendChild(probe)
    val rect = probe.getBoundingClientRect()
    container.removeChild(probe)
    val oldWidth = cellWidth
    if rect.width > 0 then
      cellWidth = rect.width / 32
    cellHeight = math.max(1.0, math.ceil(config.fontSize * config.lineHeight))
    container.style.setProperty("--uni-term-cw", s"${cellWidth}px")
    if cellWidth != oldWidth then
      // Block and line characters are drawn in px, so a font that loads late redraws every row
      glyphCache.clear()
      renderedGeneration = -1L
      renderedScrollback = -1L
      scheduleRender()

  // Fit the terminal to the pane. During a drag it waits for the mouseup, since a rewrap redraws
  // the rows the selection is in
  private def fit(): Unit =
    if selecting then
      fitPending = true
    else if container != null then
      fitPending = false
      val width  = container.clientWidth - 2 * config.padding
      val height = container.clientHeight - 2 * config.padding
      if width > 0 && height > 0 then
        val cols = math.max(2, math.floor(width / cellWidth).toInt)
        val rows = math.max(1, math.floor(height / cellHeight).toInt)
        if cols != terminal.cols || rows != terminal.rows then
          terminal.resize(cols, rows)
          resizeListeners.foreach(_(cols, rows))

  // ---- Rendering ----

  private def scheduleRender(): Unit =
    if frame.isEmpty then
      frame = Some(win.requestAnimationFrame(_ => renderNow()))

  private[dom] def renderNow(): Unit =
    frame = None
    if container != null then
      if selecting then
        renderWhileSelecting()
      else
        renderAll()

  private def isAtBottom: Boolean =
    container.scrollTop + container.clientHeight >= container.scrollHeight - 2

  private def renderAll(): Unit =
    val screen   = terminal.screen
    val atBottom = isAtBottom || followingFrom.exists(container.scrollTop >= _ - 1)
    followingFrom = None
    val switched  = screen.isAlternate != renderedAlternate
    val selection =
      if switched && !renderedAlternate then
        // Set the normal screen's selection aside until the program leaves the alternate screen
        markSelection()
        if marked.isDefined then
          win.getSelection().removeAllRanges()
        None
      else
        keptSelection()
    val screenTop = renderedTotal
    val settled   = settleScrolledOff()
    val rebuild   =
      screen.scrollbackVersion != renderedScrollback || screen.generation != renderedGeneration
    if screen.scrollbackVersion != renderedScrollback then
      rebuildScrollback(screen)
    else
      appendScrollback(screen)
      if screen.marksVersion != renderedMarks then
        remarkScrollback(screen)
    renderedMarks = screen.marksVersion
    scrollbackEl.style.display =
      if screen.isAlternate then
        "none"
      else
        ""
    if screen.generation != renderedGeneration then
      rebuildScreen(screen)
    else
      drawChangedRows(screen, all = false)
    screen.clearDirty()
    val renumbered = screen.numberingVersion != renderedNumbering
    renderedNumbering = screen.numberingVersion
    renderedAlternate = screen.isAlternate
    if switched && !screen.isAlternate then
      restoreMarked(onlyIfUnused = true)
    else if !switched then
      if screen.isAlternate then
        // Full-screen programs redraw in place, so the selection stays on its cells
        selection.foreach(k => restoreSelection(k.shifted(renderedTotal - screenTop), rebuild))
      else if marked.isDefined then
        restoreMarked(onlyIfUnused = false)
      else if !renumbered then
        selection.foreach(restoreSelection(_, rebuild || settled))
    cursorRowDrawn = screen.cursorRow
    placeInput(screen)
    if atBottom then
      container.scrollTop = container.scrollHeight.toDouble

  end renderAll

  // Draw the screen rows that changed since the last frame, or all of them
  private def drawChangedRows(screen: Screen, all: Boolean): Unit =
    val redraw =
      Array.tabulate(screen.rows)(row =>
        all || screen.isDirty(row) || row == cursorRowDrawn || row == screen.cursorRow ||
          (stale.nonEmpty && stale.contains(screenRows(row)))
      )
    if detectsUrls then
      // A changed row can change a URL that spans the other rows of its wrapped line
      var up = screen.rows - 1
      while up > 0 do
        if redraw(up) && screen.line(up).isWrapped then
          redraw(up - 1) = true
        up -= 1
      var down = 0
      while down + 1 < screen.rows do
        if redraw(down) && screen.line(down + 1).isWrapped then
          redraw(down + 1) = true
        down += 1
    val held = heldRows
    var row  = 0
    while row < screen.rows do
      if redraw(row) then
        drawUnlessHeld(screenRows(row), held)(drawRow(_, screen.line(row), row))
      row += 1

  // Chromium restarts a held drag when the text at an end of the selection is replaced, so the rows
  // at its ends wait until the drag moves on or ends
  private def heldRows: Seq[dom.Element] =
    if !selecting then
      Nil
    else
      val sel  = win.getSelection()
      val ends =
        if sel == null || sel.rangeCount == 0 then
          Nil
        else
          Seq(sel.anchorNode, sel.focusNode).flatMap(rowOf)
      pressedRow.toSeq ++ ends

  private def drawUnlessHeld(el: dom.HTMLElement, held: Seq[dom.Element])(
      draw: dom.HTMLElement => Unit
  ): Unit =
    if held.exists(_ eq el) then
      if !stale.contains(el) then
        stale += el
    else
      stale -= el
      draw(el)

  // Draw new output while the user drags a selection, without moving the rows it is in
  private def renderWhileSelecting(): Unit =
    val screen = terminal.screen
    val added  = screen.scrollbackTotal - renderedTotal
    // What redraws everything waits for the mouseup, as does more output than the scrollback holds
    if screen.scrollbackVersion == renderedScrollback && screen.generation == renderedGeneration &&
      scrolledOff.size + added <= screen.scrollback.size
    then
      if added > 0 then
        scrollOff(screen, added.toInt)
      drawChangedRows(screen, all = added > 0)
      screen.clearDirty()
      cursorRowDrawn = screen.cursorRow

  // Lines scrolled off during a drag. Their rows stay in place, and new rows go below
  private def scrollOff(screen: Screen, added: Int): Unit =
    renderedTotal = screen.scrollbackTotal
    val held    = heldRows
    val leaving = math.min(added, screenRows.size)
    var i       = screen.scrollback.size - added
    screenRows
      .take(leaving)
      .foreach { el =>
        val index = i
        drawUnlessHeld(el, held)(drawRow(_, screen.scrollback(index), -1, index))
        i += 1
      }
    scrolledOff ++= screenRows.take(leaving)
    screenRows.remove(0, leaving)
    while i < screen.scrollback.size do
      val el = staticRow(screen.scrollback(i), i)
      screenEl.appendChild(el)
      scrolledOff += el
      i += 1
    while screenRows.size < screen.rows do
      val el = newRow()
      screenEl.appendChild(el)
      screenRows += el
    while scrollbackRows > 0 && scrollbackRows + scrolledOff.size > screen.scrollback.size do
      scrollbackEl.removeChild(scrollbackEl.firstChild)
      scrollbackRows -= 1
      // The browser keeps the text in place, so the pane scrolls up by the row
      followingFrom = followingFrom.map(_ - cellHeight)

  // After a drag, move the rows that scrolled off during it to the scrollback, and draw those that
  // waited. Returns true when it moved any.
  private def settleScrolledOff(): Boolean =
    val moved = scrolledOff.nonEmpty
    if moved then
      scrolledOff.foreach(scrollbackEl.appendChild)
      scrollbackRows += scrolledOff.size
      val waiting = scrolledOff.filter(stale.contains).toList
      scrolledOff.clear()
      waiting.foreach { el =>
        stale -= el
        val index = rowNumber(el).map(lineIndex).getOrElse(-1)
        if index >= 0 && index < terminal.screen.scrollback.size then
          drawRow(el, lineAt(index), -1, index)
      }
    moved

  private def rebuildScrollback(screen: Screen): Unit =
    scrollbackEl.textContent = ""
    var i = 0
    while i < screen.scrollback.size do
      scrollbackEl.appendChild(staticRow(screen.scrollback(i), i))
      i += 1
    scrollbackRows = screen.scrollback.size
    renderedScrollback = screen.scrollbackVersion
    renderedTotal = screen.scrollbackTotal

  // Add lines that scrolled off since the last frame, and drop lines the scrollback evicted
  private def appendScrollback(screen: Screen): Unit =
    val added =
      math.min(screen.scrollbackTotal - renderedTotal, screen.scrollback.size.toLong).toInt
    renderedTotal = screen.scrollbackTotal
    var i = screen.scrollback.size - added
    while i < screen.scrollback.size do
      scrollbackEl.appendChild(staticRow(screen.scrollback(i), i))
      i += 1
    scrollbackRows += added
    while scrollbackRows > screen.scrollback.size do
      scrollbackEl.removeChild(scrollbackEl.firstChild)
      scrollbackRows -= 1

  // Update the prompt markers of scrollback rows, e.g. after a command whose prompt scrolled off
  // finished. Rows match scrollback lines one to one.
  private def remarkScrollback(screen: Screen): Unit =
    val rows = scrollbackEl.children
    var i    = 0
    while i < rows.length && i < screen.scrollback.size do
      rows(i).setAttribute("class", rowClass(screen.scrollback(i)))
      i += 1

  // Redraw every visible row, e.g. after a resize or a switch to the alternate screen
  private def rebuildScreen(screen: Screen): Unit =
    screenEl.textContent = ""
    screenRows.clear()
    stale.clear()
    var row = 0
    while row < screen.rows do
      val el = newRow()
      screenEl.appendChild(el)
      screenRows += el
      drawRow(el, screen.line(row), row)
      row += 1
    renderedGeneration = screen.generation

  private def newRow(): dom.HTMLElement =
    val el = doc.createElement("div").asInstanceOf[dom.HTMLElement]
    el.className = "uni-term-row"
    el.style.height = s"${cellHeight}px"
    el

  // A scrollback line, `index` in the scrollback
  private def staticRow(line: Line, index: Int): dom.HTMLElement =
    val el = newRow()
    drawRow(el, line, -1, index)
    el

  // Draw a screen row
  private def drawRow(el: dom.HTMLElement, line: Line, row: Int): Unit = drawRow(
    el,
    line,
    row,
    terminal.screen.scrollback.size + row
  )

  // Draw a line as runs of cells that share a style. `row` is the screen row, or -1 for scrollback;
  // `index` is the line's index in the view's lines (see lineAt).
  private def drawRow(el: dom.HTMLElement, line: Line, row: Int, index: Int): Unit =
    val screen    = terminal.screen
    val cursorCol =
      if row >= 0 && row == screen.cursorRow && screen.isCursorVisible then
        screen.cursorCol
      else
        -1
    el.textContent = ""
    el.className = rowClass(line)
    val urls          = detectedUrls(index)
    val text          = StringBuilder()
    var runStyle      = ""
    var runLink: Link = null
    var runCursor     = false
    def flush(): Unit =
      if text.nonEmpty then
        el.appendChild(span(text.toString, runStyle, runLink, runCursor))
        text.clear()
    var col = 0
    val n   = line.length
    while col < n do
      val flags = line.flags(col)
      if (flags & CellFlags.WideTail) == 0 then
        val isCursor = col == cursorCol
        val wide     = (flags & CellFlags.Wide) != 0
        val style    = cellStyle(line, col, isCursor, wide)
        val link     = linkOf(line, col, urls)
        val glyph    = glyphCss(line.codePoint(col))
        if glyph.nonEmpty then
          // A block or line character, drawn to fill its cell
          flush()
          el.appendChild(span(line.cellText(col), style + glyph, link, isCursor))
          runStyle = ""
          runLink = null
          runCursor = false
        else
          if style != runStyle || link != runLink || isCursor != runCursor || wide then
            flush()
            runStyle = style
            runLink = link
            runCursor = isCursor
          text.append(line.cellText(col))
          if wide then
            flush()
            runStyle = ""
      col += 1
    flush()

  end drawRow

  private def rowClass(line: Line): String =
    if !line.isPromptStart then
      "uni-term-row"
    else
      line.exitCode match
        case None =>
          "uni-term-row uni-term-prompt"
        case Some(0) =>
          "uni-term-row uni-term-prompt uni-term-ok"
        case Some(_) =>
          "uni-term-row uni-term-prompt uni-term-failed"

  // CSS of the characters drawn by the view, by code point, for the current cell size
  private val glyphCache = mutable.HashMap.empty[Int, String]

  private def glyphCss(cp: Int): String =
    if TerminalGlyphs.isCustom(cp) then
      glyphCache.getOrElseUpdate(cp, TerminalGlyphs.css(cp, cellWidth, cellHeight))
    else
      ""

  // The link of a cell: its OSC 8 hyperlink, else a URL detected in the text. OSC 8 cells are never
  // detected, even when their URI's scheme is not allowed.
  private def linkOf(line: Line, col: Int, urls: Array[Link]): Link =
    val id = line.link(col)
    if id != 0 then
      hyperlinks.getOrElseUpdate(
        id,
        terminal
          .hyperlink(id)
          .filter(TerminalLink.isAllowed(_, config.linkSchemes))
          .map(Link(_, detected = false))
          .orNull
      )
    else if urls != null && col < urls.length then
      urls(col)
    else
      null

  private def span(text: String, style: String, link: Link, isCursor: Boolean): dom.Node =
    if style.isEmpty && link == null && !isCursor then
      doc.createTextNode(text)
    else
      val s = doc.createElement("span").asInstanceOf[dom.HTMLElement]
      s.textContent = text
      if style.nonEmpty then
        s.style.cssText = style
      if isCursor then
        s.className = "uni-term-cursor"
      if link != null then
        s.className = (s.className + " uni-term-link").trim
        s.setAttribute("data-uri", link.uri)
        if link.detected then
          s.setAttribute("data-detected", "")
        s.setAttribute("title", linkTitle(link.uri))
      s

  // ---- Detected URLs ----

  // OSC 8 links by hyperlink id; ids are never reused for another URI
  private val hyperlinks = mutable.HashMap.empty[Int, Link]

  // The lines the view draws: the scrollback, then the screen. On the alternate screen, its rows
  // do not continue scrollback lines.
  private def lineAt(index: Int): Line =
    val screen = terminal.screen
    if screen.isAlternate && index >= screen.scrollback.size then
      screen.line(index - screen.scrollback.size)
    else
      screen.historyLine(index)

  private def lineCount: Int =
    val screen = terminal.screen
    if screen.isAlternate then
      screen.scrollback.size + screen.rows
    else
      screen.historySize

  // Detection finds only http and https URLs, so it is off when neither scheme opens
  private lazy val detectsUrls: Boolean =
    config.urlDetection && Seq("http", "https").exists(config.linkSchemes.contains)

  // The URL at each column of a line, found in the whole wrapped line around it, or null when the
  // line shows no URL
  private def detectedUrls(index: Int): Array[Link] =
    if !detectsUrls then
      null
    else
      val screen = terminal.screen
      val lo     =
        if screen.isAlternate && index >= screen.scrollback.size then
          screen.scrollback.size
        else
          0
      // On the alternate screen, scrollback lines do not continue onto the screen either
      val hi =
        if screen.isAlternate && index < screen.scrollback.size then
          screen.scrollback.size
        else
          lineCount
      var first = index
      while first > lo && index - first < MaxWrappedLines && lineAt(first).isWrapped do
        first -= 1
      var last = index
      while last + 1 < hi && last - index < MaxWrappedLines && lineAt(last + 1).isWrapped do
        last += 1
      // The text of the wrapped line, and the column of `index` each character belongs to
      val text    = StringBuilder()
      val charCol = mutable.ArrayBuffer.empty[Int]
      var i       = first
      while i <= last do
        val line = lineAt(i)
        var col  = 0
        while col < line.length do
          val t = line.cellText(col)
          text.append(t)
          var k = 0
          while k < t.length do
            charCol += (
              if i == index then
                col
              else
                -1
            )
            k += 1
          col += 1
        i += 1
      if text.indexOf("://") < 0 then
        null
      else
        val matches = TerminalLink.findUrls(text.toString)
        val urls    = Array.ofDim[Link](lineAt(index).length)
        var found   = false
        matches.foreach { m =>
          if TerminalLink.isAllowed(m.uri, config.linkSchemes) then
            val link = Link(m.uri, detected = true)
            var c    = m.start
            while c < m.end do
              val col = charCol(c)
              if col >= 0 then
                urls(col) = link
                found = true
              c += 1
        }
        if found then
          urls
        else
          null

  end detectedUrls

  // The 16 base colors refer to the theme's CSS variables, so setTheme recolors drawn cells
  private def color(c: Int, default: String): String =
    if CellColor.isPalette(c) then
      val i = CellColor.index(c)
      if i < 16 then
        AnsiColors(i)
      else
        theme.paletteColor(i)
    else if CellColor.isRgb(c) then
      f"#${CellColor.rgbValue(c)}%06x"
    else
      default

  private def cellStyle(line: Line, col: Int, isCursor: Boolean, wide: Boolean): String =
    val flags   = line.flags(col)
    val screen  = terminal.screen
    var fg      = color(line.fg(col), DefaultFg)
    var bg      = color(line.bg(col), "")
    val inverse = ((flags & CellFlags.Inverse) != 0) != screen.isReverseVideo
    if inverse then
      val f = fg
      fg =
        if bg.isEmpty then
          DefaultBg
        else
          bg
      bg = f
    val blockCursor = isCursor && focused && screen.cursorShape == CursorStyle.Block
    if blockCursor then
      bg = CursorColor
      fg = DefaultBg
    val sb = StringBuilder()
    if fg != DefaultFg then
      sb.append(s"color: ${fg};")
    if bg.nonEmpty then
      sb.append(s"background: ${bg};")
    if (flags & CellFlags.Bold) != 0 then
      sb.append("font-weight: bold;")
    if (flags & CellFlags.Dim) != 0 then
      sb.append("opacity: 0.6;")
    if (flags & CellFlags.Italic) != 0 then
      sb.append("font-style: italic;")
    if (flags & CellFlags.Invisible) != 0 then
      sb.append("color: transparent;")
    val decorations = Seq(
      (CellFlags.Underline, "underline"),
      (CellFlags.Strikethrough, "line-through"),
      (CellFlags.Overline, "overline")
    ).collect {
      case (f, d) if (flags & f) != 0 =>
        d
    }
    if decorations.nonEmpty then
      // Only the line, so a link's dotted or solid style from the stylesheet still applies
      sb.append(s"text-decoration-line: ${decorations.mkString(" ")};")
    if wide then
      sb.append("display: inline-block; width: calc(var(--uni-term-cw) * 2);")
    if isCursor && !blockCursor then
      val shadow =
        if !focused then
          s"inset 0 0 0 1px ${CursorColor}"
        else if screen.cursorShape == CursorStyle.Bar then
          s"inset 2px 0 0 ${CursorColor}"
        else
          s"inset 0 -2px 0 ${CursorColor}"
      sb.append(s"box-shadow: ${shadow};")
    sb.toString

  end cellStyle

  // Keep the hidden textarea at the cursor, so the IME candidate window opens there
  private def placeInput(screen: Screen): Unit =
    val firstRow = screenRows.headOption
    firstRow.foreach { el =>
      input.style.left = s"${config.padding + screen.cursorCol * cellWidth}px"
      input.style.top = s"${el.offsetTop + screen.cursorRow * cellHeight}px"
    }

  // ---- Input ----

  private def installInput(): Unit =
    listen(input, "keydown", (e: dom.Event) => onKeyDown(e.asInstanceOf[dom.KeyboardEvent]))
    listen(input, "compositionstart", (_: dom.Event) => composing = true)
    listen(
      input,
      "compositionend",
      (e: dom.Event) =>
        composing = false
        val data = e.asInstanceOf[dom.CompositionEvent].data
        input.value = ""
        if data != null && data.nonEmpty then
          terminal.sendText(data)
    )
    listen(
      input,
      "input",
      (e: dom.Event) =>
        val composingNow = composing || e.asInstanceOf[js.Dynamic].isComposing == (true: js.Any)
        if !composingNow then
          val text = input.value
          input.value = ""
          if text.nonEmpty then
            terminal.sendText(text)
    )
    listen(
      input,
      "paste",
      (e: dom.Event) =>
        val ce   = e.asInstanceOf[dom.ClipboardEvent]
        val text = ce.clipboardData.getData("text/plain")
        e.preventDefault()
        if text.nonEmpty then
          terminal.paste(text)
    )
    listen(
      input,
      "focus",
      (_: dom.Event) =>
        focused = true
        terminal.setFocused(true)
        redrawCursor()
    )
    listen(
      input,
      "blur",
      (_: dom.Event) =>
        focused = false
        terminal.setFocused(false)
        redrawCursor()
    )
    // Keys pressed while the pane (not the textarea) has focus, e.g. after selecting text
    listen(
      container,
      "keydown",
      (e: dom.Event) =>
        if e.target != input then
          val ke = e.asInstanceOf[dom.KeyboardEvent]
          if !isCopy(ke) then
            input.focus()
            onKeyDown(ke)
    )

  end installInput

  // renderNow always redraws the cursor row
  private def redrawCursor(): Unit = scheduleRender()

  private def isCopy(e: dom.KeyboardEvent): Boolean =
    val key = e.key.toLowerCase
    key == "c" && (e.metaKey || (e.ctrlKey && e.shiftKey)) && selectedText.nonEmpty

  private def selectedText: String =
    val sel = win.getSelection()
    if sel == null then
      ""
    else
      sel.toString

  // Cmd+Up/Down on macOS, Ctrl+Shift+Up/Down elsewhere
  private def isPromptJump(e: dom.KeyboardEvent): Boolean =
    (e.key == "ArrowUp" || e.key == "ArrowDown") && !e.altKey && (
      if isMac then
        e.metaKey && !e.ctrlKey && !e.shiftKey
      else
        e.ctrlKey && e.shiftKey && !e.metaKey
    )

  private def onKeyDown(e: dom.KeyboardEvent): Unit =
    if !(composing || Keyboard.isComposing(e)) then
      if isPromptJump(e) then
        e.preventDefault()
        if e.key == "ArrowUp" then
          scrollToPreviousPrompt()
        else
          scrollToNextPrompt()
      else if e.metaKey || (e.ctrlKey && e.shiftKey && (e.key == "C" || e.key == "V")) then
        // Leave Cmd shortcuts and Ctrl+Shift+C/V to the browser (copy, paste, app menus)
        ()
      else
        val printable = e.key.codePointCount(0, e.key.length) == 1
        // AltGr (reported as Ctrl+Alt on Windows) and macOS Option compose characters such as `@`
        val composesText =
          e.getModifierState("AltGraph") || (e.altKey && isMac && !config.macOptionIsMeta)
        if printable && ((!e.ctrlKey && !e.altKey) || composesText) then
          // Typed text arrives through the input event, which also handles dead keys
          ()
        else
          // Alt+letter is Meta+letter; use the physical key since macOS Option changes the character
          val name =
            if e.altKey && printable && e.code.startsWith("Key") && e.code.length == 4 then
              val c = e.code.charAt(3)
              if e.shiftKey then
                c.toString
              else
                c.toLower.toString
            else
              e.key
          if terminal.sendKey(name, e.ctrlKey, e.altKey, e.shiftKey && !printable, false) then
            e.preventDefault()
            scrollToBottom()

  private lazy val isMac: Boolean = win.navigator.platform.toLowerCase.contains("mac")

  // ---- Links ----

  private def linkModifierLabel: String =
    if isMac then
      "Cmd"
    else
      "Ctrl"

  private def linkTitle(uri: String): String = s"${linkModifierLabel}+click to open ${uri}"

  // A scrollback row drawn before the rest of a long URL arrived has the cut-off URL, so read it
  // again when the pointer enters the link
  private def refreshLink(e: dom.Event): Unit =
    e.target match
      case AnyRealm.Element(el) =>
        Option(el.closest(".uni-term-link[data-detected]")).foreach { l =>
          currentUrl(l).foreach { uri =>
            if l.getAttribute("data-uri") != uri then
              l.setAttribute("data-uri", uri)
              l.setAttribute("title", linkTitle(uri))
          }
        }
      case _ =>

  // Cmd opens links on macOS, Ctrl elsewhere
  private def linkModifier(meta: Boolean, ctrl: Boolean): Boolean =
    if isMac then
      meta
    else
      ctrl

  private def linkAt(e: dom.MouseEvent): Option[String] =
    e.target match
      case AnyRealm.Element(el) =>
        Option(el.closest(".uni-term-link")).flatMap { l =>
          if l.hasAttribute("data-detected") then
            // Read the URL from the lines now: its row may have been drawn before the rest of a
            // long URL arrived
            currentUrl(l).orElse(Option(l.getAttribute("data-uri")))
          else
            Option(l.getAttribute("data-uri"))
        }
      case _ =>
        None

  // The URL now detected at the first cell of a drawn link
  private def currentUrl(link: dom.Element): Option[String] =
    val row = link.closest(".uni-term-row")
    if row == null then
      None
    else
      for
        number <- rowNumber(row)
        index = lineIndex(number)
        if index >= 0 && index < lineCount
        col <- columnAt(row, link, 0)
        urls = detectedUrls(index)
        if urls != null && col < urls.length && urls(col) != null
      yield urls(col).uri

  // A modifier click on a link opens it, even while a program tracks the mouse
  private def linkClick(e: dom.MouseEvent): Option[String] =
    if linkModifier(e.metaKey, e.ctrlKey) then
      linkAt(e)
    else
      None

  private def openLink(uri: String): Unit =
    // Checked again, in case the handler or the DOM changed after the row was drawn
    if TerminalLink.isAllowed(uri, config.linkSchemes) then
      linkHandler match
        case Some(handler) =>
          handler(uri)
        case None =>
          win.open(uri, "_blank", "noopener,noreferrer")

  // Show the "open" affordance while the modifier is held
  private def showLinkModifier(held: Boolean): Unit =
    if container != null then
      if held then
        container.classList.add("uni-term-link-mod")
      else
        container.classList.remove("uni-term-link-mod")

  private def scrollToBottom(): Unit = container.scrollTop = container.scrollHeight.toDouble

  // ---- Selection ----

  // Draw the rows held while the user dragged a selection
  private def endSelecting(): Unit =
    if selecting then
      selecting = false
      pressedRow = None
      scheduleRender()
      if fitPending then
        fit()

  // A selection end, by line number (see rowNumber) and cell column, with the DOM node it was in
  private case class SelectionEnd(number: Long, col: Int, node: dom.Node)

  private case class KeptSelection(anchor: SelectionEnd, focus: SelectionEnd):
    def shifted(lines: Long): KeptSelection = KeptSelection(
      anchor.copy(number = anchor.number + lines),
      focus.copy(number = focus.number + lines)
    )

  // Follow the normal screen's selection through a resize or behind the alternate screen
  private def markSelection(): Unit =
    if container != null && marked.isEmpty && !renderedAlternate &&
      terminal.screen.numberingVersion == renderedNumbering
    then
      marked = keptSelection().map { k =>
        val screen = terminal.screen
        (screen.addMark(k.anchor.number, k.anchor.col), screen.addMark(k.focus.number, k.focus.col))
      }

  private def dropMarks(): Unit =
    marked.foreach { (a, f) =>
      terminal.screen.removeMark(a)
      terminal.screen.removeMark(f)
    }
    marked = None

  // Select the marked text again. With `onlyIfUnused`, only when the user neither typed nor
  // selected something else meanwhile, here or in another field of the page.
  private def restoreMarked(onlyIfUnused: Boolean): Unit =
    marked.foreach { (a, f) =>
      val sel    = win.getSelection()
      val active = doc.activeElement
      val unused =
        (sel == null || sel.isCollapsed) &&
          (active == null || (active eq doc.body) || (active eq container))
      if !onlyIfUnused || unused then
        restoreSelection(
          KeptSelection(
            SelectionEnd(a.lineNumber, a.column, null),
            SelectionEnd(f.lineNumber, f.column, null)
          ),
          force = true
        )
    }
    dropMarks()

  // The selection in the pane before rows redraw, when there is one to keep
  private def keptSelection(): Option[KeptSelection] =
    val sel = win.getSelection()
    if sel == null || sel.rangeCount == 0 || sel.isCollapsed then
      None
    else
      for
        anchor <- selectionEnd(sel.anchorNode, sel.anchorOffset)
        focus  <- selectionEnd(sel.focusNode, sel.focusOffset)
      yield KeptSelection(anchor, focus)

  private def selectionEnd(node: dom.Node, offset: Int): Option[SelectionEnd] =
    for
      row    <- rowOf(node)
      number <- rowNumber(row)
      col    <- columnAt(row, node, offset)
    yield SelectionEnd(number, col, node)

  // The drawn row a node is in
  private def rowOf(node: dom.Node): Option[dom.Element] =
    val el =
      node match
        case AnyRealm.Element(e) =>
          e
        case null =>
          null
        case n =>
          n.parentNode match
            case AnyRealm.Element(e) =>
              e
            case _ =>
              null
    if el == null || !container.contains(el) then
      None
    else
      Option(el.closest(".uni-term-row"))

  // Put the selection back on its lines after rows redrew. A selection whose line left the
  // scrollback is dropped.
  private def restoreSelection(kept: KeptSelection, force: Boolean): Unit =
    // A redrawn row replaces its text nodes; an end in a row element itself shifts silently
    def moved(end: SelectionEnd): Boolean =
      !end.node.isConnected || end.node.nodeType == dom.Node.ELEMENT_NODE
    if force || moved(kept.anchor) || moved(kept.focus) then
      val sel = win.getSelection()
      (position(kept.anchor), position(kept.focus)) match
        case (Some((an, ao)), Some((fn, fo))) =>
          sel.asInstanceOf[js.Dynamic].setBaseAndExtent(an, ao, fn, fo)
        case _ =>
          sel.removeAllRanges()

  // The DOM position of a selection end in the drawn rows
  private def position(end: SelectionEnd): Option[(dom.Node, Int)] = rowElement(end.number).map {
    row =>
      var width  = 0
      var result = Option.empty[(dom.Node, Int)]
      var last   = Option.empty[(dom.Node, Int)]
      textNodes(row).foreach { node =>
        val text = node.textContent
        var i    = 0
        while result.isEmpty && i < text.length do
          if width >= end.col then
            result = Some((node, i))
          else
            val cp = text.codePointAt(i)
            width += DisplayWidth.ofCodePoint(cp)
            i += Character.charCount(cp)
        if result.isEmpty then
          last = Some((node, text.length))
      }
      result.orElse(last).getOrElse((row, row.childNodes.length))
  }

  // The text nodes of a row, in order: text runs and the text of styled spans
  private def textNodes(row: dom.Node): Seq[dom.Node] =
    val nodes = row.childNodes
    (0 until nodes.length).flatMap { i =>
      val n = nodes(i)
      if n.nodeType == dom.Node.TEXT_NODE then
        Seq(n)
      else
        textNodes(n)
    }

  // The cell column of a DOM position in a row: the width of the row's text before it
  private def columnAt(row: dom.Element, node: dom.Node, offset: Int): Option[Int] =
    try
      val range = doc.createRange()
      range.setStart(row, 0)
      range.setEnd(node, offset)
      Some(DisplayWidth.of(range.toString))
    catch
      case _: Throwable =>
        None

  // The number of a drawn row's line, counted from the first line written to the terminal, so a
  // line keeps its number when it scrolls into the scrollback
  private def rowNumber(row: dom.Element): Option[Long] =
    if row.parentNode == scrollbackEl then
      var i       = 0
      var sibling = row.previousElementSibling
      while sibling != null do
        i += 1
        sibling = sibling.previousElementSibling
      Some(renderedTotal - scrolledOff.size - scrollbackRows + i)
    else
      val r = screenRows.indexOf(row)
      if r >= 0 then
        Some(renderedTotal + r)
      else
        val o = scrolledOff.indexOf(row)
        Option.when(o >= 0)(renderedTotal - scrolledOff.size + o)

  // The drawn row of a line number
  private def rowElement(number: Long): Option[dom.Element] =
    val i = number - (renderedTotal - scrollbackRows)
    if i >= 0 && i < scrollbackRows then
      Some(scrollbackEl.children(i.toInt))
    else
      val r = number - renderedTotal
      if r >= 0 && r < screenRows.size then
        Some(screenRows(r.toInt))
      else
        None

  // The index in lineAt of a line number, for the emulator's current lines
  private def lineIndex(number: Long): Int =
    val screen = terminal.screen
    (number - (screen.scrollbackTotal - screen.scrollback.size)).toInt

  // ---- Mouse ----

  private def installMouse(): Unit =
    listen(
      container,
      "mousedown",
      (e: dom.Event) =>
        val me = e.asInstanceOf[dom.MouseEvent]
        // A press replaces the selection set aside when the alternate screen opened
        if renderedAlternate then
          dropMarks()
        if tracking(me) && linkClick(me).isEmpty then
          me.preventDefault()
          mouseButton = buttonOf(me.button)
          sendMouse(me, MouseAction.Press, mouseButton)
          input.focus()
        else if me.button == 0 then
          // The browser starts a text selection: keep the rows at its ends until the drag ends
          selecting = true
          pressedRow = rowOf(me.target.asInstanceOf[dom.Node])
          followingFrom = Option.when(isAtBottom)(container.scrollTop)
    )
    listen(
      win,
      "mouseup",
      (e: dom.Event) =>
        val me = e.asInstanceOf[dom.MouseEvent]
        if mouseButton != MouseButton.None && tracking(me) then
          sendMouse(me, MouseAction.Release, mouseButton)
        mouseButton = MouseButton.None
        endSelecting()
    )
    listen(
      container,
      "mousemove",
      (e: dom.Event) =>
        val me = e.asInstanceOf[dom.MouseEvent]
        showLinkModifier(linkModifier(me.metaKey, me.ctrlKey))
        if tracking(me) then
          sendMouse(me, MouseAction.Move, mouseButton)
    )
    // Pressing or releasing the modifier over a link updates the affordance without a mouse move
    val modifierKeys: js.Function1[dom.Event, Unit] =
      (e: dom.Event) =>
        val ke = e.asInstanceOf[dom.KeyboardEvent]
        showLinkModifier(linkModifier(ke.metaKey, ke.ctrlKey))
    listen(win, "keydown", modifierKeys)
    listen(win, "keyup", modifierKeys)
    listen(
      win,
      "blur",
      (_: dom.Event) =>
        showLinkModifier(false)
        endSelecting()
    )
    // Dragging selected text is a drag and drop, which ends without a mouseup
    listen(container, "dragstart", (_: dom.Event) => endSelecting())
    listen(container, "mouseover", refreshLink)
    listen(container, "mouseleave", (_: dom.Event) => showLinkModifier(false))
    listen(
      container,
      "click",
      (e: dom.Event) =>
        val me = e.asInstanceOf[dom.MouseEvent]
        linkClick(me) match
          case Some(uri) =>
            me.preventDefault()
            openLink(uri)
          case None =>
            // Focus for typing, unless the user just selected text to copy
            if selectedText.isEmpty then
              input.focus()
    )
    listen(
      container,
      "wheel",
      (e: dom.Event) =>
        val we     = e.asInstanceOf[dom.WheelEvent]
        val screen = terminal.screen
        if tracking(we) && we.deltaY != 0 then
          we.preventDefault()
          val button =
            if we.deltaY < 0 then
              MouseButton.WheelUp
            else
              MouseButton.WheelDown
          sendMouse(we, MouseAction.Press, button)
        else if screen.isAlternate && we.deltaY != 0 then
          // Full-screen programs without mouse support (less, man) scroll with arrow keys
          we.preventDefault()
          val key =
            if we.deltaY < 0 then
              "ArrowUp"
            else
              "ArrowDown"
          (0 until 3).foreach(_ => terminal.sendKey(key))
    )

  end installMouse

  // Shift bypasses mouse tracking so the user can still select text
  private def tracking(e: dom.MouseEvent): Boolean =
    terminal.inputModes.mouseTracking != MouseTracking.Off && !e.shiftKey

  private def buttonOf(b: Int): MouseButton =
    b match
      case 0 =>
        MouseButton.Left
      case 1 =>
        MouseButton.Middle
      case 2 =>
        MouseButton.Right
      case _ =>
        MouseButton.None

  private def sendMouse(e: dom.MouseEvent, action: MouseAction, button: MouseButton): Unit =
    screenRows
      .headOption
      .foreach { first =>
        val rect   = first.getBoundingClientRect()
        val col    = math.floor((e.clientX - rect.left) / cellWidth).toInt
        val row    = math.floor((e.clientY - rect.top) / cellHeight).toInt
        val screen = terminal.screen
        terminal.sendMouse(
          MouseEvent(
            action,
            button,
            row = math.max(0, math.min(screen.rows - 1, row)),
            col = math.max(0, math.min(screen.cols - 1, col)),
            shift = e.shiftKey,
            alt = e.altKey,
            ctrl = e.ctrlKey
          )
        )
      }

end TerminalView

object TerminalView:
  // A link drawn on cells: an OSC 8 hyperlink, or a URL detected in the text
  private case class Link(uri: String, detected: Boolean)

  // How far URL detection looks for the rest of a wrapped line, in rows each way
  private val MaxWrappedLines = 32

  // Theme colors as the CSS variables TerminalTheme.cssVariables defines
  private val AnsiColors  = Array.tabulate(16)(i => s"var(--uni-term-${i})")
  private val DefaultFg   = "var(--uni-term-fg)"
  private val DefaultBg   = "var(--uni-term-bg)"
  private val CursorColor = "var(--uni-term-cursor)"
