/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import wvlet.uni.text.syntax.SyntaxHighlighter

import scala.collection.mutable.ArrayBuffer

/**
  * The colored lines and gutter rows of a [[CodeEditor]], for its shown lines. Long texts have
  * elements only for the lines near the view, between two spacers. The text area lays out every
  * line by itself, so the position of a line follows from the height of a row, and with word wrap
  * from the rows each line takes.
  *
  * @param newGutterRow
  *   makes the gutter row of a line
  */
private[ui] class CodeRows(doc: CodeFolds, wordWrap: Boolean, newGutterRow: () => dom.HTMLElement):
  import CodeRows.*

  private var input: dom.html.TextArea     = null
  private var overlay: dom.HTMLElement     = null
  private var gutterInner: dom.HTMLElement = null
  private var probe: dom.HTMLElement       = null
  private var ruler: dom.HTMLElement       = null
  private var glyphs: dom.HTMLElement      = null
  private var above: dom.HTMLElement       = null
  private var below: dom.HTMLElement       = null
  private var gutterAbove: dom.HTMLElement = null

  // The lines with elements are [first, first + lineEls.size)
  private var first     = 0
  private val lineEls   = ArrayBuffer.empty[dom.HTMLElement]
  private val gutterEls = ArrayBuffer.empty[dom.HTMLElement]
  private var rowHeight = 0.0
  // With word wrap: the text width, the rows each line takes, and the rows above each line
  private var glyphWidth            = 0.0
  private var textWidth             = 0.0
  private val rowCounts             = ArrayBuffer.empty[Int]
  private var rowsAbove: Array[Int] = null

  /** Start with no lines in emptied `overlay` and `gutterInner`; `probe` is a hidden element */
  def mount(
      input: dom.html.TextArea,
      overlay: dom.HTMLElement,
      gutterInner: dom.HTMLElement,
      probe: dom.HTMLElement
  ): Unit =
    this.input = input
    this.overlay = overlay
    this.gutterInner = gutterInner
    this.probe = probe
    probe.innerHTML = ""
    ruler = newDiv("uni-code-ruler")
    ruler.textContent = "\n" * rulerRows
    probe.appendChild(ruler)
    glyphs = newDiv("uni-code-glyphs")
    probe.appendChild(glyphs)
    above = newDiv("")
    below = newDiv("")
    gutterAbove = newDiv("")
    overlay.appendChild(above)
    overlay.appendChild(below)
    gutterInner.appendChild(gutterAbove)
    first = 0
    lineEls.clear()
    gutterEls.clear()
    rowCounts.clear()
    rowsAbove = null
    textWidth = 0
    glyphWidth = glyphs.offsetWidth
    measureRow()

  end mount

  /** Elements that change their height or width with the font */
  def fontProbes: Seq[dom.Element] = Seq(ruler, glyphs)

  def firstLine: Int = first
  def endLine: Int   = first + lineEls.size

  /** The element of a line, when it is near the view */
  def lineEl(line: Int): Option[dom.HTMLElement] = lineEls.lift(line - first)

  def gutterRow(line: Int): Option[dom.HTMLElement] = gutterEls.lift(line - first)
  def gutterRows: collection.Seq[dom.HTMLElement]   = gutterEls

  /** The top of a line in the overlay */
  def top(line: Int): Double    = above.offsetTop + rowsBefore(line) * rowHeight
  def height(line: Int): Double = (rowsBefore(line + 1) - rowsBefore(line)) * rowHeight

  /** The line at `y` in the overlay, or the nearest one */
  def lineAt(y: Double): Int =
    val row =
      if rowHeight > 0 then
        math.floor((y - above.offsetTop) / rowHeight).toInt
      else
        0
    var lo = 0
    var hi = math.max(0, doc.size - 1)
    if wordWrap then
      while lo < hi do
        val mid = (lo + hi + 1) / 2
        if rowsBefore(mid) <= row then
          lo = mid
        else
          hi = mid - 1
      lo
    else
      math.max(lo, math.min(row, hi))

  private def rowsBefore(line: Int): Int =
    if !wordWrap then
      line
    else
      if rowsAbove == null then
        rowsAbove = rowCounts.scanLeft(0)(_ + _).toArray
      rowsAbove(line)

  /** Mirror a change of the shown lines, which already have their new tokens */
  def change(c: CodeFolds.ShownChange): Unit =
    val end = endLine
    if wordWrap then
      rowCounts.patchInPlace(c.at, Seq.fill(c.added)(1), c.removed)
      rowsAbove = null
    if c.at + c.removed <= first && c.at < first then
      first += c.added - c.removed
    else if c.at < end || lineEls.isEmpty then
      val head = math.max(0, c.at - first)
      val tail = math.min(lineEls.size, c.at + c.removed - first)
      first = math.min(first, c.at)
      if c.added > fullLines then
        // Too many lines to draw up to the rest: `render` draws those near the view
        removeEls(head, lineEls.size)
        insertEls(head, c.at, c.at + minMargin)
      else
        removeEls(head, tail)
        insertEls(head, c.at, c.at + c.added)
    if wordWrap then
      // The gutter's new rows, or a scrollbar, may have changed the text's width
      if fitWidth() then
        measureWraps(0, doc.size)
        sizeGutterRows(first until endLine)
      else
        measureWraps(c.at, c.at + c.added)
        sizeGutterRows(c.at until c.at + c.added)
    placeSpacers()

  /** Draw the lines of `range` that have elements again */
  def repaint(range: Range): Unit =
    for i <- math.max(range.start, first) until math.min(range.end, endLine) do
      paint(lineEls(i - first), i)

  /** Make elements for the lines near the view; true when the lines with elements changed */
  def render(): Boolean =
    val n          = doc.size
    val (from, to) =
      if n <= fullLines then
        (0, n)
      else if rowHeight == 0 then
        // Not laid out, as in a hidden tab
        (0, fullLines)
      else
        val y       = input.scrollTop
        val top     = lineAt(y)
        val bottom  = lineAt(y + input.clientHeight) + 1
        val margin  = math.max(bottom - top, minMargin)
        val covered =
          (first == 0 || top - margin / 4 >= first) &&
            (endLine == n || bottom + margin / 4 <= endLine) && top >= first && bottom <= endLine
        if covered && lineEls.size <= 2 * (bottom - top + 2 * margin) then
          (first, endLine)
        else
          (math.max(0, top - margin), math.min(n, bottom + margin))
    val changed = from != first || to != endLine
    if changed then
      if from >= endLine || to <= first then
        removeEls(0, lineEls.size)
        first = from
      else
        removeEls(math.min(to, endLine) - first, lineEls.size)
        if from > first then
          removeEls(0, from - first)
          first = from
        else
          val oldFirst = first
          first = from
          insertEls(0, from, oldFirst)
      insertEls(lineEls.size, endLine, to)
      if wordWrap then
        sizeGutterRows(first until endLine)
      placeSpacers()
    changed

  end render

  /** The editor's size or font changed: measure again what depends on it */
  def resized(): Unit =
    val oldHeight = rowHeight
    measureRow()
    if wordWrap then
      val widthChanged = fitWidth()
      val oldGlyphs    = glyphWidth
      glyphWidth = glyphs.offsetWidth
      if widthChanged || oldHeight != rowHeight || oldGlyphs != glyphWidth then
        measureWraps(0, doc.size)
        sizeGutterRows(first until endLine)
    placeSpacers()

  private def placeSpacers(): Unit =
    val n           = doc.size
    val firstNumber =
      if first < n then
        doc.docLine(first)
      else
        first
    above.style.height = s"${rowsBefore(first) * rowHeight}px"
    gutterAbove.style.height = above.style.height
    below.style.height = s"${(rowsBefore(n) - rowsBefore(endLine)) * rowHeight}px"
    gutterInner.style.setProperty("counter-reset", s"uni-code-line ${firstNumber}")

  private def insertEls(at: Int, from: Int, until: Int): Unit =
    if from < until then
      val anchor       = lineEls.lift(at).getOrElse(below)
      val gutterAnchor = gutterEls.lift(at).orNull
      val els          = (from until until).map { i =>
        val el = newDiv("uni-code-line")
        paint(el, i)
        el
      }
      val rows = (from until until).map { i =>
        newGutterRow()
      }
      els.foreach(overlay.insertBefore(_, anchor))
      rows.foreach(gutterInner.insertBefore(_, gutterAnchor))
      lineEls.insertAll(at, els)
      gutterEls.insertAll(at, rows)

  private def removeEls(from: Int, until: Int): Unit =
    if from < until then
      for i <- from until until do
        overlay.removeChild(lineEls(i))
        gutterInner.removeChild(gutterEls(i))
      lineEls.remove(from, until - from)
      gutterEls.remove(from, until - from)

  private def paint(el: dom.HTMLElement, line: Int): Unit =
    el.innerHTML = SyntaxHighlighter.lineHtml(doc.line(line), doc.tokens(line))
    if doc.isClosedShown(line) then
      // Without text of its own, so the columns of the line stay the same
      el.appendChild(newDiv("uni-code-fold-badge"))

  private def sizeGutterRows(lines: Range): Unit =
    for i <- math.max(lines.start, first) until math.min(lines.end, endLine) do
      sizeGutterRow(gutterEls(i - first), i)

  private def sizeGutterRow(row: dom.HTMLElement, line: Int): Unit =
    if rowHeight > 0 then
      row.style.height = s"${height(line)}px"

  /**
    * The browser rounds a row's height in its own units, and an error grows with every line above:
    * measure many rows without that rounding, and take out a CSS scale of an ancestor
    */
  private def measureRow(): Unit =
    val box = ruler.getBoundingClientRect()
    rowHeight =
      if box.width > 0 then
        box.height / rulerRows / (box.width / rulerWidth)
      else
        0.0

  /**
    * Give the overlay and the wrap measurements the text area's width, without its scrollbar; true
    * when it changed
    */
  private def fitWidth(): Boolean =
    val style   = AnyRealm.windowOf(input).getComputedStyle(input)
    val padding =
      style.paddingLeft.stripSuffix("px").toDoubleOption.getOrElse(0.0) +
        style.paddingRight.stripSuffix("px").toDoubleOption.getOrElse(0.0)
    val width   = input.clientWidth
    val changed = textWidth != width - padding
    if changed then
      textWidth = width - padding
      overlay.style.width = s"${width}px"
    changed

  /** Count the rows of lines `[from, until)` by laying them out as plain text */
  private def measureWraps(from: Int, until: Int): Unit =
    if rowHeight > 0 && textWidth > 0 then
      var i = from
      while i < until do
        val end = math.min(until, i + measuredLines)
        val box = newDiv("")
        box.style.width = s"${textWidth}px"
        val els = (i until end).map { k =>
          val el = newDiv("uni-code-line")
          el.textContent = doc.line(k)
          box.appendChild(el)
          el
        }
        probe.appendChild(box)
        els
          .indices
          .foreach(k =>
            rowCounts(i + k) = math.max(1, math.round(els(k).offsetHeight / rowHeight).toInt)
          )
        probe.removeChild(box)
        i = end
      rowsAbove = null

  private def newDiv(cls: String): dom.HTMLElement =
    val el = dom.document.createElement("div").asInstanceOf[dom.HTMLElement]
    if cls.nonEmpty then
      el.className = cls
    el

end CodeRows

private[ui] object CodeRows:
  /** Texts up to this many lines have elements for all of them */
  val fullLines             = 200
  private val minMargin     = 20
  private val measuredLines = 5000
  // The size of `.uni-code-ruler`
  private val rulerRows  = 100
  private val rulerWidth = 1000

end CodeRows
