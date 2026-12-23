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

/** A place in a text: a line and a column, both from 0 */
private[ui] case class LineCol(line: Int, col: Int)

/**
  * The part of a text that find in selection searches. It keeps to its text while people edit.
  *
  * @param whole
  *   true for whole lines, whose columns don't count
  */
private[ui] case class FindScope(start: LineCol, end: LineCol, whole: Boolean):

  def contains(m: FindMatch): Boolean =
    whole ||
      ((m.line > start.line || m.start >= start.col) && (m.line < end.line || m.end <= end.col))

  /**
    * The scope after an edit, or `None` when the edit removed all of it
    *
    * @param caret
    *   the caret after the edit, which tells where a character went into a run of the same one
    */
  def moved(
      c: CodeLines.Change,
      lines: collection.IndexedSeq[String],
      caret: LineCol
  ): Option[FindScope] =
    if whole then
      movedLines(c, lines)
    else
      val s = FindScope.moved(start, isStart = true, c, lines, caret)
      val e = FindScope.moved(end, isStart = false, c, lines, caret)
      Option.when(s.line < e.line || (s.line == e.line && s.col < e.col))(
        FindScope(s, e, whole = false)
      )

  private def movedLines(
      c: CodeLines.Change,
      lines: collection.IndexedSeq[String]
  ): Option[FindScope] =
    val changedEnd = c.at + c.removed
    val shift      = c.added - c.removed
    val lastNew    = c.at + c.added - 1
    val first      =
      if start.line < c.at then
        start.line
      else if start.line >= changedEnd then
        start.line + shift
      else
        math.min(start.line, math.max(c.at, lastNew))
    val last =
      if end.line < c.at then
        end.line
      else if end.line >= changedEnd - 1 then
        end.line + shift
      else
        math.min(end.line, lastNew)
    Option.when(first <= last && first < lines.size)(
      FindScope(LineCol(first, 0), LineCol(last, 0), whole = true)
    )

end FindScope

private[ui] object FindScope:
  /** The scope of a selection; one that spans lines takes them as a whole, as in Monaco */
  def of(start: LineCol, end: LineCol): FindScope =
    if end.line > start.line then
      // A selection that ends at a line start leaves that line out
      val last =
        if end.col == 0 then
          end.line - 1
        else
          end.line
      FindScope(LineCol(start.line, 0), LineCol(last, 0), whole = true)
    else
      FindScope(start, end, whole = false)

  private def moved(
      p: LineCol,
      isStart: Boolean,
      c: CodeLines.Change,
      lines: collection.IndexedSeq[String],
      caret: LineCol
  ): LineCol =
    if p.line < c.at then
      p
    else if p.line >= c.at + c.removed then
      LineCol(p.line + c.added - c.removed, p.col)
    else if c.added == 0 then
      if isStart || c.at == 0 then
        LineCol(c.at, 0)
      else
        LineCol(c.at - 1, lines(c.at - 1).length)
    else if c.added == c.removed then
      // Each line changed in place, as when commenting or indenting several lines
      val caretCol =
        if caret.line == p.line then
          caret.col
        else
          -1
      LineCol(
        p.line,
        movedOffset(p.col, isStart, c.oldLines(p.line - c.at), lines(p.line), caretCol)
      )
    else
      val now    = lines.slice(c.at, c.at + c.added)
      val offset = movedOffset(
        offsetOf(LineCol(p.line - c.at, p.col), c.oldLines),
        isStart,
        c.oldLines.mkString("\n"),
        now.mkString("\n"),
        if caret.line >= c.at && caret.line < c.at + c.added then
          offsetOf(LineCol(caret.line - c.at, caret.col), now)
        else
          -1
      )
      var line = 0
      var col  = offset
      while col > now(line).length do
        col -= now(line).length + 1
        line += 1
      LineCol(c.at + line, col)

  private def offsetOf(p: LineCol, lines: collection.IndexedSeq[String]): Int =
    var off = p.col
    for i <- 0 until p.line do
      off += lines(i).length + 1
    off

  /** Where offset `x` of `before` is in `after`. Text put in at an edge stays outside. */
  private def movedOffset(
      x: Int,
      isStart: Boolean,
      before: String,
      after: String,
      caret: Int
  ): Int =
    val min    = math.min(before.length, after.length)
    var prefix = 0
    while prefix < min && before.charAt(prefix) == after.charAt(prefix) do
      prefix += 1
    var suffix = 0
    while suffix < min &&
      before.charAt(before.length - 1 - suffix) == after.charAt(after.length - 1 - suffix)
    do
      suffix += 1
    // Both can cover the same characters, as in `a` to `aa`; an edit leaves the caret at its end
    val common  = math.min(min, prefix + suffix)
    val atCaret =
      if caret >= 0 then
        math.min(suffix, after.length - caret)
      else
        suffix
    val tail =
      if common - atCaret <= prefix then
        atCaret
      else
        common - prefix
    val head      = common - tail
    val oldEnd    = before.length - tail
    val newEnd    = after.length - tail
    val insertion = head == oldEnd
    if x < head || (x == head && !(isStart && insertion)) then
      x
    else if x >= oldEnd then
      x + newEnd - oldEnd
    else if isStart then
      newEnd
    else
      head

  end movedOffset

end FindScope
