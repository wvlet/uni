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
import wvlet.uni.dom.Keyboard

import scala.collection.mutable.ArrayBuffer

/**
  * The find and replace bar of a [[CodeEditor]]: a query field over the editor's top right, match
  * boxes in its decorations layer, and the current match selected in the text area.
  *
  * @param lines
  *   the editor's lines, updated in place
  * @param lineEls
  *   the overlay element of each line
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
    lineEls: collection.IndexedSeq[dom.HTMLElement],
    replace: (Int, Int, String, Int) => Unit,
    reveal: () => Unit,
    relayout: () => Unit,
    mac: Boolean
):
  import CodeFind.*

  private val bar         = el("div", "uni-code-find")
  private val toggle      = button("Toggle replace", "▸")
  private val query       = textInput("Find")
  private val count       = el("span", "uni-code-find-count")
  private val caseButton  = button("Match case", "Aa")
  private val prevButton  = button("Previous match (Shift+Enter)", "↑")
  private val nextButton  = button("Next match (Enter)", "↓")
  private val closeBtn    = button("Close (Escape)", "×")
  private val replacement = textInput("Replace")
  private val replaceOne  = button("Replace (Enter)", "Replace")
  private val replaceAll  = button("Replace all", "All")
  private val matchEls    = ArrayBuffer.empty[dom.HTMLElement]

  // Matches as (line, column), in text order
  private var matches       = IndexedSeq.empty[(Int, Int)]
  private var current       = -1
  private var matchCase     = false
  private var anchor        = 0
  private var lineOffsets   = Array.emptyIntArray
  private var openState     = false
  private var replaceOpen   = false
  private var replaceForbid = false

  locally {
    val findRow = row(query, count, caseButton, prevButton, nextButton, closeBtn)
    val replRow = row(replacement, replaceOne, replaceAll)
    replRow.classList.add("uni-code-find-replace")
    val rows = el("div", "uni-code-find-rows")
    rows.appendChild(findRow)
    rows.appendChild(replRow)
    bar.appendChild(toggle)
    bar.appendChild(rows)
    bar.setAttribute("role", "search")
    count.setAttribute("aria-live", "polite")
    caseButton.setAttribute("aria-pressed", "false")
    toggle.setAttribute("aria-expanded", "false")
    root.appendChild(bar)

    on(query, "input")(_ => search(select = true))
    // On the bar, so Esc and Mod-F work from its buttons too
    on(bar, "keydown")(e => onKey(e.asInstanceOf[dom.KeyboardEvent]))
    on(toggle, "click") { _ =>
      val show = !replaceOpen
      setReplace(show, focusField = show)
    }
    on(caseButton, "click") { _ =>
      matchCase = !matchCase
      caseButton.setAttribute("aria-pressed", matchCase.toString)
      search(select = true)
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
  def open(withReplace: Boolean, readOnly: Boolean): Unit =
    replaceForbid = readOnly
    val sel = input.value.substring(input.selectionStart, input.selectionEnd)
    anchor = input.selectionStart
    if sel.nonEmpty && !sel.contains('\n') then
      query.value = sel
    openState = true
    bar.setAttribute("data-state", "open")
    setReplace(withReplace || (replaceOpen && !readOnly), focusField = withReplace)
    toggle.style.display =
      if readOnly then
        "none"
      else
        ""
    if !withReplace then
      query.focus()
      query.select()
    makeRoom()
    search(select = sel.isEmpty || sel.contains('\n'))

  /** Hide the bar and its match boxes, and return focus to the text with the current match */
  def close(): Unit =
    if openState then
      openState = false
      bar.removeAttribute("data-state")
      matches = IndexedSeq.empty
      current = -1
      draw()
      root.removeAttribute("data-find")
      relayout()
      input.focus()

  /** The text changed: find the matches again, without moving the selection */
  def textChanged(): Unit =
    if openState then
      search(select = false)

  /** The view scrolled or resized: draw the boxes of the matches near it */
  def redraw(): Unit =
    if openState then
      draw()

  private def setReplace(show: Boolean, focusField: Boolean): Unit =
    replaceOpen = show && !replaceForbid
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
    if !Keyboard.isComposing(e) then
      val mod =
        if mac then
          e.metaKey
        else
          e.ctrlKey
      if e.key == "Escape" && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey then
        e.preventDefault()
        close()
      else if e.key == "Enter" && inReplace && mod && e.altKey then
        e.preventDefault()
        replaceEvery()
      else if e.key == "Enter" && inField && !mod && !e.altKey then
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
    val q      = query.value
    val starts = ArrayBuffer.empty[(Int, Int)]
    lineOffsets = new Array[Int](lines.size)
    var off = 0
    var i   = 0
    while i < lines.size do
      lineOffsets(i) = off
      if q.nonEmpty then
        starts ++= find(lines(i), q, matchCase).map((i, _))
      off += lines(i).length + 1
      i += 1
    matches = starts.toIndexedSeq
    val from =
      if select then
        anchor
      else
        input.selectionStart
    current = matches.indexWhere(m => offsetOf(m) >= from)
    if current < 0 && matches.nonEmpty then
      current = 0
    if select && current >= 0 then
      selectCurrent()
    else
      draw()
    showCount()

  private def step(forward: Boolean): Unit =
    if matches.nonEmpty then
      current =
        if forward then
          (current + 1) % matches.size
        else
          (current - 1 + matches.size) % matches.size
      anchor = offsetOf(matches(current))
      selectCurrent()
      showCount()

  private def selectCurrent(): Unit =
    val s = offsetOf(matches(current))
    input.setSelectionRange(s, s + query.value.length)
    reveal()
    revealColumn(matches(current))
    unhide(matches(current))
    draw()

  /** Replace the current match, then select the next one */
  private def replaceCurrent(): Unit =
    if replaceOpen && current >= 0 then
      val s   = offsetOf(matches(current))
      val e   = s + query.value.length
      val rep = replacement.value
      edit(s, e, rep, s + rep.length) {
        anchor = s + rep.length
        search(select = true)
      }

  /** Replace every match in one undo step */
  private def replaceEvery(): Unit =
    if replaceOpen && matches.nonEmpty then
      val qlen  = query.value.length
      val rep   = replacement.value
      val first = offsetOf(matches.head)
      val last  = offsetOf(matches.last) + qlen
      val v     = input.value
      val sb    = StringBuilder()
      var pos   = first
      matches.foreach { m =>
        val s = offsetOf(m)
        sb.append(v.substring(pos, s)).append(rep)
        pos = s + qlen
      }
      val n = matches.size
      edit(first, last, sb.toString, first + sb.length) {
        anchor = input.selectionStart
        search(select = false)
      }
      count.textContent = s"Replaced ${n}"

  /**
    * Replace text, then run `after` while the text area still has focus: the browser's editing
    * command edits the focused field, and a selection set from a button doesn't stay
    */
  private def edit(start: Int, end: Int, s: String, caret: Int)(after: => Unit): Unit =
    val back = dom.document.activeElement
    input.focus()
    replace(start, end, s, caret)
    after
    back match
      case b: dom.HTMLElement if b ne input =>
        b.focus()
      case _ =>
        ()

  private def showCount(): Unit =
    count.textContent =
      if query.value.isEmpty then
        ""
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

  private def offsetOf(m: (Int, Int)): Int = lineOffsets(m._1) + m._2

  /** Scroll a match out from under the bar */
  private def unhide(m: (Int, Int)): Unit = rects(m._1, m._2, m._2 + query.value.length)
    .headOption
    .foreach { r =>
      val b = bar.getBoundingClientRect()
      if r.bottom > b.top && r.top < b.bottom && r.right > b.left && r.left < b.right then
        input.scrollTop = math.max(0.0, input.scrollTop - (b.bottom - r.top))
    }

  /** Without word wrap, scroll sideways so that the match is in view */
  private def revealColumn(m: (Int, Int)): Unit = rects(m._1, m._2, m._2 + query.value.length)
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
    if matches.nonEmpty && lineEls.nonEmpty then
      val top     = input.scrollTop - input.clientHeight
      val bottom  = input.scrollTop + 2 * input.clientHeight
      val first   = firstLineBelow(top)
      val qlen    = query.value.length
      var k       = firstMatchFrom(first)
      var visible = true
      while visible && k < matches.size && boxes.size < maxBoxes do
        val (l, c) = matches(k)
        if l >= lineEls.size || lineEls(l).offsetTop > bottom then
          visible = false
        else
          rects(l, c, c + qlen).foreach(r => boxes += ((r, k == current)))
        k += 1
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

  end draw

  private def firstLineBelow(y: Double): Int =
    var lo = 0
    var hi = lineEls.size - 1
    while lo < hi do
      val mid = (lo + hi) / 2
      val e   = lineEls(mid)
      if e.offsetTop + e.offsetHeight <= y then
        lo = mid + 1
      else
        hi = mid
    lo

  private def firstMatchFrom(line: Int): Int =
    var lo = 0
    var hi = matches.size
    while lo < hi do
      val mid = (lo + hi) / 2
      if matches(mid)._1 < line then
        lo = mid + 1
      else
        hi = mid
    lo

  /** The screen boxes of columns `[from, until)` of a line, one per wrapped row */
  private def rects(line: Int, from: Int, until: Int): Seq[dom.DOMRect] =
    val walker = dom.document.createTreeWalker(lineEls(line), dom.NodeFilter.SHOW_TEXT, null, false)
    val range  = dom.document.createRange()
    var pos    = 0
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
  private val maxBoxes = 2000

  /** The columns where `query` starts in `line`, without overlaps */
  def find(line: String, query: String, matchCase: Boolean): Seq[Int] =
    if query.isEmpty || line.length < query.length then
      Seq.empty
    else
      // Lowering char by char keeps every column where it was
      val (l, q) =
        if matchCase then
          (line, query)
        else
          (line.map(_.toLower), query.map(_.toLower))
      val out = ArrayBuffer.empty[Int]
      var i   = l.indexOf(q)
      while i >= 0 do
        out += i
        i = l.indexOf(q, i + q.length)
      out.toSeq

  /** Mod-F: ⌘F on macOS, Ctrl-F elsewhere (Ctrl-F moves the caret on macOS) */
  def isFindKey(e: dom.KeyboardEvent, mac: Boolean): Boolean =
    val mod =
      if mac then
        e.metaKey
      else
        e.ctrlKey
    mod && !e.altKey && !e.shiftKey && (e.key == "f" || e.key == "F")

  /** Alt-Mod-F, and Ctrl-H outside macOS, where ⌘H hides the app */
  def isReplaceKey(e: dom.KeyboardEvent, mac: Boolean): Boolean =
    val mod =
      if mac then
        e.metaKey
      else
        e.ctrlKey
    (mod && e.altKey && !e.shiftKey && (e.code == "KeyF" || e.key == "f" || e.key == "ƒ")) ||
    (!mac && e.ctrlKey && !e.altKey && !e.shiftKey && !e.metaKey && (e.key == "h" || e.key == "H"))

end CodeFind
