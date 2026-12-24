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
import wvlet.uni.dom.Keyboard

import scala.collection.mutable.ArrayBuffer

/**
  * The find and replace bar of a [[CodeEditor]]: a query field over the editor's top right, match
  * boxes in its decorations layer, and the current match selected in the text area.
  *
  * @param lines
  *   the editor's lines, updated in place
  * @param text
  *   the whole text and its selection, also while blocks are closed
  * @param rows
  *   the overlay elements of the shown lines near the view
  * @param replace
  *   the editor's undoable replace: `(start, end, text, caret)`
  * @param reveal
  *   scrolls the selection into view
  * @param relayout
  *   lays the editor out again after the space above the text changed
  */
private[ui] class CodeFind(
    root: dom.HTMLElement,
    input: dom.html.TextArea,
    overlay: dom.HTMLElement,
    decorations: dom.HTMLElement,
    lines: collection.IndexedSeq[String],
    text: CodeText,
    folds: CodeFolds,
    rows: CodeRows,
    geometry: CodeGeometry,
    replace: (Int, Int, String, Int) => Unit,
    reveal: () => Unit,
    relayout: () => Unit,
    mac: Boolean
):
  import CodeFind.*

  /** Its height changes with the width of its texts and buttons */
  val bar                 = el("div", "uni-code-find")
  private val toggle      = button("Toggle replace", "▸")
  private var query       = textInput("Find")
  private val count       = el("span", "uni-code-find-count")
  private val caseButton  = button("Match case", "Aa")
  private val wordButton  = button("Match whole word", "ab")
  private val regexButton = button("Use regular expression", ".*")
  private val scopeButton = button("Find in selection", "≡").asInstanceOf[dom.html.Button]
  private val prevButton  = button("Previous match (Shift+Enter)", "↑")
  private val nextButton  = button("Next match (Enter)", "↓")
  private val closeBtn    = button("Close (Escape)", "×")
  private var replacement = textInput("Replace")
  private val replaceOne  = button("Replace (Enter)", "Replace")
  private val replaceAll  = button("Replace all", "All")
  private val matchEls    = ArrayBuffer.empty[dom.HTMLElement]

  private val scopeEl = el("div", "uni-code-find-scope")

  // In text order
  private var matches = IndexedSeq.empty[FindMatch]
  private var current = -1
  private var options = FindOptions()
  // The query's pattern, or None when it is empty or invalid
  private var pattern = Option.empty[FindPattern]
  // The part to search, and the last text selected by hand, which can become it
  private var scope       = Option.empty[FindScope]
  private var selected    = Option.empty[FindScope]
  private var anchor      = 0
  private var lineOffsets = Array.emptyIntArray
  private var openState   = false
  private var replaceOpen = false
  // Typed in a find field since the fields were last made new
  private var fieldsTyped = false

  locally {
    val findRow = row(
      query,
      count,
      caseButton,
      wordButton,
      regexButton,
      scopeButton,
      prevButton,
      nextButton,
      closeBtn
    )
    val replRow = row(replacement, replaceOne, replaceAll)
    replRow.classList.add("uni-code-find-replace")
    val rows = el("div", "uni-code-find-rows")
    rows.appendChild(findRow)
    rows.appendChild(replRow)
    bar.appendChild(toggle)
    bar.appendChild(rows)
    bar.setAttribute("role", "search")
    count.setAttribute("aria-live", "polite")
    wordButton.classList.add("uni-code-find-word")
    Seq(caseButton, wordButton, regexButton, scopeButton).foreach(
      _.setAttribute("aria-pressed", "false")
    )
    // Under the match boxes
    decorations.insertBefore(scopeEl, decorations.firstChild)
    toggle.setAttribute("aria-expanded", "false")
    root.appendChild(bar)

    on(bar, "input") { e =>
      fieldsTyped = true
      if e.target eq query then
        search(select = true)
    }
    // Chromium keeps one undo history for the page. Replacing the fields drops their typing from it,
    // so undo in the text undoes the text's edits (`textFocused`).
    // ...and undo in a field doesn't reach the text's edits
    on(input, "beforeinput") { e =>
      val ie = e.asInstanceOf[dom.InputEvent]
      if ie.inputType.startsWith("history") && isField(AnyRealm.activeElementOf(input)) then
        e.preventDefault()
    }
    // On the bar, so Esc and Mod-F work from its buttons too
    on(bar, "keydown")(e => onKey(e.asInstanceOf[dom.KeyboardEvent]))
    on(toggle, "click") { _ =>
      val show = !replaceOpen
      setReplace(show, focusField = show)
    }
    onToggle(caseButton)(on => options = options.copy(matchCase = on))
    onToggle(wordButton)(on => options = options.copy(wholeWord = on))
    onToggle(regexButton)(on => options = options.copy(regex = on))
    onToggle(scopeButton) { on =>
      scope =
        if on then
          selected
        else
          None
      scope.foreach(s => anchor = lineOffsets(s.start.line) + s.start.col)
      select(selected)
    }
    on(prevButton, "click")(_ => step(forward = false))
    on(nextButton, "click")(_ => step(forward = true))
    on(closeBtn, "click")(_ => close())
    on(replaceOne, "click")(_ => replaceCurrent())
    on(replaceAll, "click")(_ => replaceEvery())
  }

  def isOpen: Boolean = openState

  /**
    * Show the bar and focus its query, seeded with a one-line selection of the text. With
    * `withReplace`, also show the replace row, unless the editor is read-only.
    */
  def open(withReplace: Boolean): Unit =
    val (start, end) = text.selection
    val sel          = text.value.substring(start, end)
    anchor = start
    if sel.nonEmpty && !sel.contains('\n') then
      query.value =
        if options.regex then
          FindPattern.quote(sel)
        else
          sel
    indexLines()
    select(
      if sel.contains('\n') then
        Some(scopeAt(start, end))
      else
        None
    )
    show(withReplace || replaceOpen, focusField = withReplace)
    if !withReplace then
      query.focus()
      query.select()
    search(select = sel.isEmpty || sel.contains('\n'))

  private def show(withReplace: Boolean, focusField: Boolean): Unit =
    openState = true
    bar.setAttribute("data-state", "open")
    toggle.style.display =
      if input.readOnly then
        "none"
      else
        ""
    setReplace(withReplace, focusField)

  /** The state for the bar of the text area that the editor gets when it is mounted again */
  def saved: Saved = Saved(
    query.value,
    replacement.value,
    options,
    openState,
    replaceOpen,
    scope,
    selected,
    anchor
  )

  /**
    * Continue with the state of the bar from before a remount, without taking focus or moving the
    * selection. The searched part stays only for the same text.
    */
  def restore(s: Saved, sameText: Boolean): Unit =
    query.value = s.query
    replacement.value = s.replacement
    options = s.options
    Seq(
      caseButton  -> options.matchCase,
      wordButton  -> options.wholeWord,
      regexButton -> options.regex
    ).foreach((b, on) => b.setAttribute("aria-pressed", on.toString))
    replaceOpen = s.replaceOpen
    if s.open then
      indexLines()
      if sameText then
        anchor = s.anchor
        scope = s.scope
        scopeButton.setAttribute("aria-pressed", scope.nonEmpty.toString)
      select(s.selected.filter(_ => sameText))
      show(replaceOpen, focusField = false)
      search(select = false)

  /** Hide the bar and its match boxes, and return focus to the text with the current match */
  def close(): Unit =
    if openState then
      openState = false
      bar.removeAttribute("data-state")
      matches = IndexedSeq.empty
      current = -1
      scope = None
      select(None)
      scopeButton.setAttribute("aria-pressed", "false")
      draw()
      root.removeAttribute("data-find")
      relayout()
      input.focus()

  /** The text changed: find the matches again, without moving the selection */
  def textChanged(c: CodeLines.Change): Unit =
    if openState then
      indexLines()
      val caret = positionAt(text.selection._1)
      scope = scope.flatMap(_.moved(c, lines, caret))
      select(selected.flatMap(_.moved(c, lines, caret)))
      scopeButton.setAttribute("aria-pressed", scope.nonEmpty.toString)
      search(select = false)

  /** The text got focus */
  def textFocused(): Unit = dropFieldHistory()

  /** The selection of the focused text changed: find in selection can take it */
  def selectionChanged(): Unit =
    if openState then
      val (start, end) = text.selection
      val isMatch      = matches.lift(current).exists(m => offsetOf(m) == start && endOf(m) == end)
      if !isMatch then
        select(
          if start < end then
            Some(scopeAt(start, end))
          else
            None
        )

  private def select(s: Option[FindScope]): Unit =
    selected = s
    scopeButton.disabled = selected.isEmpty && scope.isEmpty

  private def scopeAt(start: Int, end: Int): FindScope = FindScope.of(
    positionAt(start),
    positionAt(end)
  )

  private def positionAt(offset: Int): LineCol =
    var lo = 0
    var hi = lines.size - 1
    while lo < hi do
      val mid = (lo + hi + 1) / 2
      if lineOffsets(mid) <= offset then
        lo = mid
      else
        hi = mid - 1
    LineCol(lo, offset - lineOffsets(lo))

  private def onToggle(b: dom.HTMLElement)(set: Boolean => Unit): Unit =
    on(b, "click") { _ =>
      val pressed = b.getAttribute("aria-pressed") != "true"
      b.setAttribute("aria-pressed", pressed.toString)
      set(pressed)
      search(select = true)
    }

  /** The editor's size changed, which may wrap the bar's buttons */
  def resized(): Unit =
    if openState then
      makeRoom()

  /** The view scrolled: draw the boxes of the matches near it */
  def redraw(): Unit =
    if openState then
      draw()

  private def setReplace(show: Boolean, focusField: Boolean): Unit =
    replaceOpen = show && !input.readOnly
    if replaceOpen then
      bar.setAttribute("data-replace", "true")
    else
      bar.removeAttribute("data-replace")
    toggle.setAttribute("aria-expanded", replaceOpen.toString)
    toggle.textContent =
      if replaceOpen then
        "▾"
      else
        "▸"
    if replaceOpen && focusField then
      replacement.focus()
      replacement.select()
    if openState then
      makeRoom()

  /** Space above the first line for the bar, so the bar never covers it */
  private def makeRoom(): Unit =
    root.style.setProperty("--uni-code-find-space", s"${bar.offsetTop + bar.offsetHeight}px")
    root.setAttribute("data-find", "open")
    relayout()
    draw()

  private def onKey(e: dom.KeyboardEvent): Unit =
    val inReplace = e.target eq replacement
    // Enter on a button clicks it
    val inField = inReplace || (e.target eq query)
    val p       = press(e)
    if !Keyboard.isComposing(e) then
      if escapeKey.matches(p, mac) then
        e.preventDefault()
        close()
      else if inReplace && replaceAllKey.matches(p, mac) then
        e.preventDefault()
        replaceEvery()
      else if inField && (enterKey.matches(p, mac) || shiftEnterKey.matches(p, mac)) then
        e.preventDefault()
        if inReplace then
          replaceCurrent()
        else
          step(forward = !e.shiftKey)
      else if isFindKey(e, mac) then
        e.preventDefault()
        query.focus()
        query.select()
      else if isReplaceKey(e, mac) then
        e.preventDefault()
        setReplace(true, focusField = true)

  /** Find the matches of the query; with `select`, select the first one at or after the anchor */
  private def search(select: Boolean): Unit =
    pattern =
      if query.value.isEmpty then
        None
      else
        FindPattern.compile(query.value, options)
    matches =
      pattern match
        case Some(p) =>
          val (from, to) = scope.map(s => (s.start.line, s.end.line)).getOrElse((0, lines.size - 1))
          val found      = ArrayBuffer.empty[FindMatch]
          for i <- from to to do
            found ++= p.findIn(lines(i), i)
          scope.map(s => found.filter(s.contains(_))).getOrElse(found).toIndexedSeq
        case None =>
          IndexedSeq.empty
    val from =
      if select then
        anchor
      else
        text.selection._1
    pick(from, select)

  private def indexLines(): Unit =
    lineOffsets = new Array[Int](lines.size)
    var off = 0
    for i <- lines.indices do
      lineOffsets(i) = off
      off += lines(i).length + 1

  /** Make the first match at or after `from` current; with `select`, select it */
  private def pick(from: Int, select: Boolean): Unit =
    current = matches.indexWhere(m => offsetOf(m) >= from)
    if current < 0 && matches.nonEmpty then
      current = 0
    if select && current >= 0 then
      selectCurrent(open = false)
    else
      draw()
    showCount()

  private def step(forward: Boolean): Unit =
    if matches.nonEmpty then
      current =
        if current >= 0 && !folds.isShown(matches(current).line) then
          // Found while typing, but still in a closed block: show it first
          current
        else if forward then
          (current + 1) % matches.size
        else
          (current - 1 + matches.size) % matches.size
      anchor = offsetOf(matches(current))
      selectCurrent(open = true)
      showCount()

  /**
    * Select the current match. In a closed block, `open` opens the block. Typing a query doesn't:
    * its first letters match all over, so the caret goes to the block's first line instead.
    */
  private def selectCurrent(open: Boolean): Unit =
    val s = offsetOf(matches(current))
    val e = endOf(matches(current))
    if open then
      text.select(s, e)
    else
      input.setSelectionRange(folds.shownOffset(s), folds.shownOffset(e))
    reveal()
    revealColumn(matches(current))
    unhide(matches(current))
    draw()

  /** Replace the current match, then select the next one */
  private def replaceCurrent(): Unit =
    if canReplace && current >= 0 then
      val s   = offsetOf(matches(current))
      val e   = endOf(matches(current))
      val rep = replacementOf(matches(current))
      // The input event of the edit found the matches again
      edit(s, e, rep, s + rep.length) {
        anchor = s + rep.length
        pick(anchor, select = true)
      }

  /** Replace every match in one undo step */
  private def replaceEvery(): Unit =
    if canReplace && matches.nonEmpty then
      val first = offsetOf(matches.head)
      val last  = endOf(matches.last)
      val v     = input.value
      val sb    = StringBuilder()
      var pos   = first
      matches.foreach { m =>
        sb.append(v.substring(pos, offsetOf(m))).append(replacementOf(m))
        pos = endOf(m)
      }
      val n = matches.size
      edit(first, last, sb.toString, first + sb.length) {
        anchor = input.selectionStart
      }
      count.textContent = s"Replaced ${n}"

  /**
    * Replace text, then run `after` while the text area still has focus: the browser's editing
    * command edits the focused field, and a selection set from a button doesn't stay
    */
  private def edit(start: Int, end: Int, s: String, caret: Int)(after: => Unit): Unit =
    val back = AnyRealm.activeElementOf(input)
    // Focusing the text may make the fields new, so remember which one had focus
    val backField =
      if back eq query then
        1
      else if back eq replacement then
        2
      else
        0
    input.focus()
    replace(start, end, s, caret)
    after
    backField match
      case 1 =>
        query.focus()
      case 2 =>
        replacement.focus()
      case _ =>
        back match
          case AnyRealm.HTMLElement(b) if b ne input =>
            b.focus()
          case _ =>
            ()

  /** Replace only while the row is open and the editor is editable now */
  private def canReplace: Boolean =
    if replaceOpen && input.readOnly then
      setReplace(false, focusField = false)
    replaceOpen

  private def isField(e: dom.Element): Boolean = (e eq query) || (e eq replacement)

  /**
    * Put new find fields with the same text in place of the typed ones, dropping their undo steps
    */
  private def dropFieldHistory(): Unit =
    if fieldsTyped then
      fieldsTyped = false
      query = renew(query)
      replacement = renew(replacement)

  private def renew(old: dom.html.Input): dom.html.Input =
    val n = textInput(old.getAttribute("aria-label"))
    n.value = old.value
    old.parentNode.replaceChild(n, old)
    n

  private def showCount(): Unit =
    count.textContent =
      if query.value.isEmpty then
        ""
      else if pattern.isEmpty then
        "Invalid pattern"
      else if matches.isEmpty then
        "No results"
      else
        s"${current + 1} of ${matches.size}"
    bar.setAttribute(
      "data-results",
      if query.value.nonEmpty && matches.isEmpty then
        "none"
      else
        "some"
    )

  private def offsetOf(m: FindMatch): Int = lineOffsets(m.line) + m.start
  private def endOf(m: FindMatch): Int    = lineOffsets(m.line) + m.end

  private def replacementOf(m: FindMatch): String = pattern
    .map(_.replacement(lines(m.line), m, replacement.value))
    .getOrElse("")

  /** Scroll a match out from under the bar */
  private def unhide(m: FindMatch): Unit = rects(m)
    .headOption
    .foreach { r =>
      val b = bar.getBoundingClientRect()
      if r.bottom > b.top && r.top < b.bottom && r.right > b.left && r.left < b.right then
        input.scrollTop = math.max(0.0, input.scrollTop - (b.bottom - r.top))
    }

  /** Without word wrap, scroll sideways so that the match is in view */
  private def revealColumn(m: FindMatch): Unit = rects(m)
    .headOption
    .foreach { r =>
      val base = overlay.getBoundingClientRect()
      val x    = r.left - base.left
      if x < input.scrollLeft || r.right - base.left > input.scrollLeft + input.clientWidth then
        input.scrollLeft = math.max(0.0, x - input.clientWidth / 2)
    }

  /**
    * Draw boxes for the matches on lines within a screen of the visible ones; each scroll draws
    * again, so a long text with many matches costs only the boxes near the view
    */
  private def draw(): Unit =
    val boxes = ArrayBuffer.empty[(dom.DOMRect, Boolean)]
    if matches.nonEmpty then
      val top     = input.scrollTop - input.clientHeight
      val bottom  = input.scrollTop + 2 * input.clientHeight
      val first   = folds.docLine(math.max(rows.firstLine, rows.lineAt(top)))
      val last    = folds.docLine(math.min(rows.endLine - 1, rows.lineAt(bottom)))
      var k       = firstMatchFrom(first)
      var visible = true
      while visible && k < matches.size && boxes.size < maxBoxes do
        val line = matches(k).line
        if line > last then
          visible = false
        else if folds.isShown(line) then
          rects(matches(k)).foreach(r => boxes += ((r, k == current)))
          k += 1
        else
          // Past the matches in the rest of a closed block
          k = firstMatchFrom(folds.docLine(folds.shownLine(line) + 1))
    val base = overlay.getBoundingClientRect()
    while matchEls.size < boxes.size do
      val m = el("div", "uni-code-find-match")
      decorations.appendChild(m)
      matchEls += m
    matchEls
      .indices
      .foreach { i =>
        val m = matchEls(i)
        if i < boxes.size then
          val (r, cur) = boxes(i)
          m.style.left = s"${r.left - base.left}px"
          m.style.top = s"${r.top - base.top}px"
          m.style.width = s"${r.width}px"
          m.style.height = s"${r.height}px"
          m.setAttribute(
            "data-state",
            if cur then
              "current"
            else
              "visible"
          )
        else
          m.removeAttribute("data-state")
      }
    drawScope(base)

  end draw

  private def drawScope(base: dom.DOMRect): Unit =
    scope match
      case Some(s) if !s.whole && s.start.line == s.end.line =>
        // The first box to the last one, which covers the wrapped rows between them
        val boxes = rects(FindMatch(s.start.line, s.start.col, s.end.col))
        if boxes.isEmpty then
          scopeEl.removeAttribute("data-state")
        else
          val left = boxes.map(_.left).min
          val top  = boxes.map(_.top).min
          placeScope(
            s"${left - base.left}px",
            top - base.top,
            s"${boxes.map(_.right).max - left}px",
            boxes.map(_.bottom).max - top
          )
      case Some(s) =>
        val top = geometry.top(s.start.line)
        // The whole lines, at any horizontal scroll
        placeScope(
          s"${input.scrollLeft}px",
          top,
          "100%",
          geometry.top(s.end.line) + geometry.height(s.end.line) - top
        )
      case None =>
        scopeEl.removeAttribute("data-state")

  private def placeScope(left: String, top: Double, width: String, height: Double): Unit =
    scopeEl.style.left = left
    scopeEl.style.top = s"${top}px"
    scopeEl.style.width = width
    scopeEl.style.height = s"${height}px"
    scopeEl.setAttribute("data-state", "visible")

  private def firstMatchFrom(line: Int): Int =
    var lo = 0
    var hi = matches.size
    while lo < hi do
      val mid = (lo + hi) / 2
      if matches(mid).line < line then
        lo = mid + 1
      else
        hi = mid
    lo

  /** The screen boxes of columns `[from, until)` of a line, one per wrapped row */
  private def rects(m: FindMatch): Seq[dom.DOMRect] = geometry
    .lineEl(m.line)
    .toSeq
    .flatMap(rects(_, m.start, m.end))

  private def rects(lineEl: dom.HTMLElement, from: Int, until: Int): Seq[dom.DOMRect] =
    val page        = AnyRealm.documentOf(lineEl)
    val walker      = page.createTreeWalker(lineEl, dom.NodeFilter.SHOW_TEXT, null, false)
    val range       = page.createRange()
    var pos         = 0
    var started     = false
    var ended       = false
    var n: dom.Node = walker.nextNode()
    while n != null && !ended do
      val len = n.textContent.length
      if !started && from < pos + len then
        range.setStart(n, from - pos)
        started = true
      if started && until <= pos + len then
        range.setEnd(n, until - pos)
        ended = true
      pos += len
      n = walker.nextNode()
    if ended then
      val rs = range.getClientRects()
      (0 until rs.length).map(rs(_)).filter(_.width > 0)
    else
      Seq.empty

  private def on(target: dom.EventTarget, event: String)(f: dom.Event => Unit): Unit = target
    .addEventListener(event, f)

  private def el(tag: String, cls: String): dom.HTMLElement =
    val e = dom.document.createElement(tag).asInstanceOf[dom.HTMLElement]
    e.className = cls
    e

  private def button(label: String, text: String): dom.HTMLElement =
    val b = el("button", "uni-code-find-button")
    b.setAttribute("type", "button")
    b.setAttribute("aria-label", label)
    b.setAttribute("title", label)
    b.textContent = text
    b

  private def textInput(label: String): dom.html.Input =
    val i = el("input", "uni-code-find-input").asInstanceOf[dom.html.Input]
    i.`type` = "text"
    i.placeholder = label
    i.setAttribute("aria-label", label)
    i.spellcheck = false
    i.setAttribute("autocomplete", "off")
    i

  private def row(children: dom.HTMLElement*): dom.HTMLElement =
    val r = el("div", "uni-code-find-row")
    children.foreach(r.appendChild(_))
    r

end CodeFind

private[ui] object CodeFind:
  /** What a bar keeps while its editor isn't mounted */
  case class Saved(
      query: String,
      replacement: String,
      options: FindOptions,
      open: Boolean,
      replaceOpen: Boolean,
      scope: Option[FindScope],
      selected: Option[FindScope],
      anchor: Int
  )

  private val maxBoxes = 2000

  private val findKey       = KeyStroke("f", mod = true)
  private val replaceKey    = KeyStroke("f", mod = true, alt = true)
  private val ctrlHKey      = KeyStroke("h", ctrl = true)
  private val escapeKey     = KeyStroke("Escape")
  private val enterKey      = KeyStroke("Enter")
  private val shiftEnterKey = KeyStroke("Enter", shift = true)
  private val replaceAllKey = KeyStroke("Enter", mod = true, alt = true)

  private def press(e: dom.KeyboardEvent): KeyPress = KeyPress(
    e.key,
    e.code,
    e.metaKey,
    e.ctrlKey,
    e.shiftKey,
    e.altKey
  )

  /** Mod-F: ⌘F on macOS, Ctrl-F elsewhere (Ctrl-F moves the caret on macOS) */
  def isFindKey(e: dom.KeyboardEvent, mac: Boolean): Boolean = findKey.matches(press(e), mac)

  /** Alt-Mod-F, and Ctrl-H outside macOS, where ⌘H hides the app */
  def isReplaceKey(e: dom.KeyboardEvent, mac: Boolean): Boolean =
    val p = press(e)
    replaceKey.matches(p, mac) || (!mac && ctrlHKey.matches(p, mac))

end CodeFind
