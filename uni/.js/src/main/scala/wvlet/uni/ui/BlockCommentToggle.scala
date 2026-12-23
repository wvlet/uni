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

import wvlet.uni.text.syntax.BlockComment

import scala.collection.mutable.ArrayBuffer

/**
  * Mod-/ in a language with only block comments: puts one comment around the selected lines, or
  * removes the comments they consist of
  */
private[ui] object BlockCommentToggle:

  /** Replace `[start, end)` with `text`, then select `selection` */
  case class Edit(start: Int, end: Int, text: String, selection: (Int, Int))

  /** Replace `length` characters at `at` with `insert` */
  private case class Splice(at: Int, length: Int, insert: String)

  /**
    * @param from
    *   the start of the first selected line
    * @param to
    *   the end of the last selected line
    * @param inComment
    *   tells whether the character at an offset has the color of a comment
    * @return
    *   `None` when the lines are blank, or mix code with comments, since block comments don't nest
    */
  def toggle(v: String, selection: (Int, Int), from: Int, to: Int, comment: BlockComment)(
      inComment: Int => Boolean
  ): Option[Edit] =
    val open      = comment.open
    val close     = comment.close
    val codeStart = skipSpace(v, from, to)
    if codeStart == to then
      None
    else
      var codeEnd = to
      while v.charAt(codeEnd - 1).isWhitespace do
        codeEnd -= 1
      val scanFrom = enclosingOpen(v, codeStart, comment)(inComment).getOrElse(codeStart)
      val code     = v.substring(codeStart, codeEnd)
      if v.startsWith(open, scanFrom) then
        uncomment(v, scanFrom, codeEnd, comment).map(edit(v, selection, from, to, _))
      else if code.contains(open) || code.contains(close) then
        None
      else
        val splices = Seq(Splice(codeStart, 0, s"${open} "), Splice(codeEnd, 0, s" ${close}"))
        Some(edit(v, selection, from, to, splices))

  end toggle

  /** The start of the comment that began before `offset` and is still open there */
  private def enclosingOpen(v: String, offset: Int, comment: BlockComment)(
      inComment: Int => Boolean
  ): Option[Int] =
    var before = offset - 1
    while before >= 0 && v.charAt(before).isWhitespace do
      before -= 1
    if before < 0 || !inComment(offset) || !inComment(before) then
      None
    else
      val closed = v.lastIndexOf(comment.close, offset - 1)
      var at     = v.lastIndexOf(comment.open, offset - 1)
      // Skip marks inside strings
      while at > closed && !inComment(at) do
        at = v.lastIndexOf(comment.open, at - 1)
      if at > closed then
        Some(at)
      else
        None

  /** Remove the marks of the comments from `start` past `end`; `None` when code is between them */
  private def uncomment(
      v: String,
      start: Int,
      end: Int,
      comment: BlockComment
  ): Option[Seq[Splice]] =
    val splices = ArrayBuffer.empty[Splice]
    var pos     = start
    while pos < end && v.startsWith(comment.open, pos) do
      val inner    = pos + comment.open.length
      val closeAt  = v.indexOf(comment.close, inner)
      val innerEnd =
        if closeAt < 0 then
          v.length
        else
          closeAt
      // The space that commenting out added inside each mark
      val openPad =
        if inner < innerEnd && v.charAt(inner) == ' ' then
          1
        else
          0
      val closePad =
        if closeAt > inner + openPad && v.charAt(closeAt - 1) == ' ' then
          1
        else
          0
      splices += Splice(pos, comment.open.length + openPad, "")
      if closeAt >= 0 then
        splices += Splice(closeAt - closePad, comment.close.length + closePad, "")
        pos = skipSpace(v, closeAt + comment.close.length, end)
      else
        pos = v.length
    if pos >= end then
      Some(splices.toSeq)
    else
      None

  end uncomment

  private def edit(
      v: String,
      selection: (Int, Int),
      from: Int,
      to: Int,
      splices: Seq[Splice]
  ): Edit =
    val start = splices.head.at
    val end   = splices.last.at + splices.last.length
    val sb    = StringBuilder()
    var pos   = start
    splices.foreach { s =>
      sb.append(v.substring(pos, s.at)).append(s.insert)
      pos = s.at + s.length
    }
    // Where an offset is after the edit, before or after the text inserted at it
    def moved(offset: Int, afterInsert: Boolean): Int =
      splices.foldLeft(offset) { (acc, s) =>
        if s.at < offset || (s.at == offset && afterInsert) then
          acc + s.insert.length - math.min(s.length, offset - s.at)
        else
          acc
      }
    val newSelection =
      if selection._1 == selection._2 then
        // A caret stays with its text, inside the comment
        val caret = moved(selection._1, afterInsert = selection._1 < end)
        (caret, caret)
      else
        (moved(from, afterInsert = false), moved(to, afterInsert = true))
    Edit(start, end, sb.toString, newSelection)

  end edit

  private def skipSpace(v: String, from: Int, until: Int): Int =
    var i = from
    while i < until && v.charAt(i).isWhitespace do
      i += 1
    i

end BlockCommentToggle
