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
import wvlet.uni.ui.base.Rect

import scala.collection.mutable.ArrayBuffer

/**
  * Text offsets, line positions, and screen boxes of a [[CodeEditor]]'s text, measured on its
  * overlay lines
  *
  * @param doc
  *   the text's lines
  * @param folds
  *   the lines that are shown
  * @param rows
  *   the overlay elements of the lines near the view
  * @param text
  *   the whole text, also while blocks are closed
  */
private[ui] class CodeGeometry(
    doc: CodeLines,
    folds: CodeFolds,
    rows: CodeRows,
    overlay: () => dom.HTMLElement,
    text: () => String
):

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
      val range         = AnyRealm.documentOf(node).createRange()
      range.setStart(node, col - start)
      range.setEnd(node, col - start + 1)
      val rects = range.getClientRects()
      Some(
        if rects.length > 0 then
          rects(0)
        else
          range.getBoundingClientRect()
      )

  /** The element of a line, when it is shown near the view */
  def lineEl(line: Int): Option[dom.HTMLElement] =
    if folds.isShown(line) then
      rows.lineEl(folds.shownLine(line))
    else
      None

  /** The top and height of a line in the overlay, or of the closed block it is in */
  def top(line: Int): Double    = rows.top(folds.shownLine(line))
  def height(line: Int): Double = rows.height(folds.shownLine(line))

  /** The screen box of character `col` of line `line`, when the line is near the view */
  def charBoxAt(line: Int, col: Int): Option[dom.DOMRect] = lineEl(line).flatMap(el =>
    charBox(textNodes(el), col)
  )

  /**
    * The screen box of the character at `offset`: its left edge, or the end of its line when it is
    * a line break
    */
  def caretBox(offset: Int): Option[Rect] =
    if doc.lines.isEmpty then
      None
    else
      val pos = positionOf(offset)
      val i   = math.min(pos.line - 1, doc.lines.size - 1)
      val col = pos.column - 1
      val len = doc.lines(i).length
      lineEl(i) match
        case Some(el) if len > 0 =>
          val nodes = textNodes(el)
          if col < len then
            charBox(nodes, col).map(r => Rect(r.left, r.top, 0, r.height))
          else
            charBox(nodes, len - 1).map(r => Rect(r.right, r.top, 0, r.height))
        case Some(el) =>
          val r = el.getBoundingClientRect()
          Some(Rect(r.left, r.top, 0, r.height))
        case None =>
          // Far outside the view: only the line's position matters
          val base = overlay().getBoundingClientRect()
          Some(Rect(base.left, base.top + top(i), 0, height(i)))

  /** The shown line at a screen height, or the nearest one */
  def shownLineAt(y: Double): Int =
    val o = overlay()
    val r = o.getBoundingClientRect()
    // An ancestor may scale the editor
    val scale =
      if r.width > 0 then
        r.width / o.offsetWidth
      else
        1.0
    rows.lineAt((y - r.top) / scale)

  /**
    * The text offset of the character under a screen point, or `None` past a line's end. The
    * character is found by binary search on character boxes, which keep reading order with word
    * wrap too.
    */
  def offsetAtPoint(x: Double, y: Double): Option[Int] =
    val i = folds.docLine(shownLineAt(y))
    lineEl(i).flatMap { el =>
      val line = el.getBoundingClientRect()
      val len  = doc.lines(i).length
      if y < line.top || y >= line.bottom || len == 0 then
        None
      else
        val nodes              = textNodes(el)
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
        found.map(offsetOfLine(i) + _)
    }

  end offsetAtPoint

  def offsetOfLine(i: Int): Int =
    var off = 0
    var j   = 0
    while j < i do
      off += doc.lines(j).length + 1
      j += 1
    off

  def positionOf(offset: Int): TextPosition =
    val v         = text()
    val end       = math.min(offset, v.length)
    var line      = 1
    var lineStart = 0
    var next      = v.indexOf('\n')
    while next >= 0 && next < end do
      line += 1
      lineStart = next + 1
      next = v.indexOf('\n', lineStart)
    TextPosition(line, end - lineStart + 1)

end CodeGeometry
