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

import wvlet.uni.text.syntax.{Language, Token}

import scala.collection.immutable.TreeMap

/**
  * The closed blocks of a [[CodeEditor]]'s text, and the lines that stay shown. A shown line has an
  * index of its own: `docLine` and `shownLine` map between it and the line of the whole text, and
  * `docOffset` and `shownOffset` map text offsets. With nothing closed, both sides are the same and
  * nothing is stored per line.
  */
private[ui] class CodeFolds(doc: CodeLines):
  import CodeFolds.*

  // The blocks that can close, by first line
  private var blocks = TreeMap.empty[Int, CodeBlock]
  private var closed = TreeMap.empty[Int, CodeBlock]
  private var view   = Option.empty[View]

  /** Some lines are hidden */
  def nonEmpty: Boolean = view.nonEmpty

  def closedBlocks: Seq[CodeBlock]          = closed.values.toSeq
  def blockAt(line: Int): Option[CodeBlock] = closed.get(line).orElse(blocks.get(line))
  def isClosed(line: Int): Boolean          = closed.contains(line)

  // ---- The shown lines ----

  def size: Int                         = view.map(_.docLines.length).getOrElse(doc.lines.size)
  def line(i: Int): String              = doc.lines(docLine(i))
  def tokens(i: Int): IndexedSeq[Token] = doc.tokens(docLine(i))
  def isClosedShown(i: Int): Boolean    = view.nonEmpty && isClosed(docLine(i))

  def docLine(shown: Int): Int = view.map(_.docLines(shown)).getOrElse(shown)

  /** The shown line of a line of the text, or of the first line of the closed block around it */
  def shownLine(line: Int): Int = view.map(v => lastAtMost(v.docLines, line)).getOrElse(line)

  def isShown(line: Int): Boolean = view.forall(v =>
    v.docLines(lastAtMost(v.docLines, line)) == line
  )

  /** The shown lines among the lines of `range` */
  def shownLines(range: Range): Range =
    if view.isEmpty || range.isEmpty then
      range
    else
      firstShownFrom(range.start) until firstShownFrom(range.end)

  /** The first shown line at or after a line of the text */
  def firstShownFrom(line: Int): Int =
    if line >= doc.lines.size then
      size
    else if isShown(line) then
      shownLine(line)
    else
      shownLine(line) + 1

  /** The text of the shown lines */
  def text: String = (0 until size).iterator.map(line).mkString("\n")

  // ---- Offsets ----

  def docOffset(shown: Int): Int =
    view match
      case Some(v) =>
        val i = lastAtMost(v.shownStarts, shown)
        v.docStarts(i) + shown - v.shownStarts(i)
      case None =>
        shown

  /** The offset in the shown text; hidden text is at the end of its block's first line */
  def shownOffset(offset: Int): Int =
    view match
      case Some(v) =>
        val i = lastAtMost(v.docStarts, offset)
        v.shownStarts(i) + math.min(offset - v.docStarts(i), line(i).length)
      case None =>
        offset

  /**
    * The selection in the whole text. One that takes the whole last line takes the lines hidden
    * after it too, as select all must.
    */
  def docSelection(start: Int, end: Int): (Int, Int) =
    view match
      case Some(v) if start < end && end == v.length && start <= v.shownStarts.last =>
        (docOffset(start), v.docLength)
      case _ =>
        (docOffset(start), docOffset(end))

  // ---- Changes: each returns what it did to the shown lines ----

  def clear(): Unit =
    blocks = TreeMap.empty
    closed = TreeMap.empty
    view = None

  /** Find the blocks of a text whose lines all have tokens */
  def findBlocks(language: Language): Option[ShownChange] =
    blocks = TreeMap.from(
      CodeBlocks
        .find(doc.lines, doc.tokens, doc.startState, language.closingPairs)
        .iterator
        .map(b => b.line -> b)
    )
    // A closed block goes with its first line, which may no longer start one
    show(closed.keysIterator.flatMap(blocks.get))

  def close(line: Int): Option[ShownChange] = show(closed.valuesIterator ++ blocks.get(line))
  def open(line: Int): Option[ShownChange]  = show(closed.removed(line).valuesIterator)
  def closeAll(): Option[ShownChange]       = show(blocks.valuesIterator)
  def openAll(): Option[ShownChange]        = show(Iterator.empty)

  /** Close these blocks of the same text again */
  def restore(bs: Seq[CodeBlock]): Option[ShownChange] = show(bs.iterator)

  /** Open the blocks that hide `line` */
  def reveal(line: Int): Option[ShownChange] =
    if isShown(line) then
      None
    else
      show(closed.valuesIterator.filterNot(_.hides(line)))

  /**
    * The first line of the innermost open block around `line`, to close next, or `None` when there
    * is no more
    */
  def nextToClose(line: Int): Option[Int] =
    blocks
      .rangeTo(line)
      .valuesIterator
      .filter(b => !isClosed(b.line) && (b.line == line || b.hides(line)))
      .map(_.line)
      .maxOption

  /** The lines of the text changed: closed blocks move with their first line, or open with it */
  def textChanged(c: CodeLines.Change): ShownChange =
    // Found again once the lines have tokens
    blocks = TreeMap.empty
    if closed.isEmpty then
      ShownChange(c.at, c.removed, c.added)
    else
      val oldSize = doc.lines.size + c.removed - c.added
      val old     = view
      val shift   = c.added - c.removed
      val after   = c.at + c.removed
      closed = TreeMap.from(
        closed
          .valuesIterator
          .flatMap { b =>
            if after <= b.line then
              Some(CodeBlock(b.line + shift, b.end + shift))
            else if c.at > b.end then
              Some(b)
            else if c.at > b.line && after <= b.end + 1 && b.end + shift > b.line then
              Some(CodeBlock(b.line, b.end + shift))
            else
              None
          }
          .map(b => b.line -> b)
      )
      updateView()
      changeFrom(old, oldSize) { line =>
        if line < c.at then
          line
        else if line >= after then
          line + shift
        else
          -1
      }
    end if

  end textChanged

  private def show(bs: Iterator[CodeBlock]): Option[ShownChange] =
    val old     = view
    val updated = TreeMap.from(bs.map(b => b.line -> b))
    if updated == closed then
      None
    else
      closed = updated
      updateView()
      Some(changeFrom(old, doc.lines.size)(identity))

  /**
    * The shown lines that differ from those of `old`, a view of a text with `oldSize` lines.
    * `moved` is where an old line of the text is now, or -1 when it is gone.
    */
  private def changeFrom(old: Option[View], oldSize: Int)(moved: Int => Int): ShownChange =
    val before               = old.map(_.docLines.length).getOrElse(oldSize)
    val now                  = size
    def same(i: Int, j: Int) = moved(old.map(_.docLines(i)).getOrElse(i)) == docLine(j)
    val most                 = math.min(before, now)
    var p                    = 0
    while p < most && same(p, p) do
      p += 1
    var s = 0
    while s < most - p && same(before - 1 - s, now - 1 - s) do
      s += 1
    ShownChange(p, before - p - s, now - p - s)

  private def updateView(): Unit =
    view =
      if closed.isEmpty then
        None
      else
        Some(View(doc.lines, closed.valuesIterator))

end CodeFolds

private[ui] object CodeFolds:
  /** `removed` shown lines from `at` became `added` new ones */
  case class ShownChange(at: Int, removed: Int, added: Int)

  /** The shown lines of a text with closed blocks */
  private class View(lines: collection.IndexedSeq[String], closed: Iterator[CodeBlock]):
    val docLines: Array[Int] =
      val shown = Array.newBuilder[Int]
      var i     = 0
      closed.foreach { b =>
        // A block inside a closed one hides nothing more, unless it is longer
        while i <= b.line do
          shown += i
          i += 1
        i = math.max(i, b.end + 1)
      }
      while i < lines.size do
        shown += i
        i += 1
      shown.result()

    // Where each shown line starts, in the whole text and in the shown one
    val docStarts   = new Array[Int](docLines.length)
    val shownStarts = new Array[Int](docLines.length)
    // The lengths of both texts
    private var docEnd   = 0
    private var shownEnd = 0
    locally {
      var k = 0
      for i <- lines.indices do
        if k < docLines.length && docLines(k) == i then
          docStarts(k) = docEnd
          shownStarts(k) = shownEnd
          shownEnd += lines(i).length + 1
          k += 1
        docEnd += lines(i).length + 1
    }

    def docLength: Int = docEnd - 1
    def length: Int    = shownEnd - 1

  end View

  /** The index of the last value at most `x` in increasing `values`, which start at 0 */
  private def lastAtMost(values: Array[Int], x: Int): Int =
    var lo = 0
    var hi = values.length - 1
    while lo < hi do
      val mid = (lo + hi + 1) / 2
      if values(mid) <= x then
        lo = mid
      else
        hi = mid - 1
    lo

end CodeFolds
