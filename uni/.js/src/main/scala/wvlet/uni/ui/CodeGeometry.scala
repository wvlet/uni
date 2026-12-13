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
import wvlet.uni.ui.base.Rect

import scala.collection.mutable.ArrayBuffer

/**
  * Text offsets, line positions, and screen boxes of a [[CodeEditor]]'s text, measured on its
  * overlay lines
  *
  * @param lines
  *   the text's lines
  * @param lineEls
  *   the overlay element of each line
  * @param text
  *   the current text
  */
private[ui] class CodeGeometry(
    lines: ArrayBuffer[String],
    lineEls: ArrayBuffer[dom.HTMLElement],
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

  /** The screen box of character `col` of line `line` */
  def charBoxAt(line: Int, col: Int): Option[dom.DOMRect] = charBox(textNodes(lineEls(line)), col)

  /**
    * The screen box of the character at `offset`: its left edge, or the end of its line when it is
    * a line break
    */
  def caretBox(offset: Int): Option[Rect] =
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
  def offsetAtPoint(x: Double, y: Double): Option[Int] =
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

  def offsetOfLine(i: Int): Int =
    var off = 0
    var j   = 0
    while j < i do
      off += lines(j).length + 1
      j += 1
    off

  def positionOf(offset: Int): TextPosition =
    val v      = text()
    val before = v.substring(0, math.min(offset, v.length))
    val line   = before.count(_ == '\n') + 1
    val col    = before.length - (before.lastIndexOf('\n') + 1) + 1
    TextPosition(line, col)

end CodeGeometry
