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

import wvlet.uni.text.syntax.{ClosingPair, Token, TokenKind}

/** Indent rules that CodeEditor applies as the user types, as Monaco does */
private[ui] object AutoIndent:

  private def isIndent(c: Char): Boolean = c == ' ' || c == '\t'

  /**
    * The start of the text Enter replaces: the line start when the line holds only indent up to the
    * caret and nothing after it, so the line Enter leaves keeps no trailing spaces
    */
  def enterFrom(text: String, start: Int, end: Int): Int =
    val lineStart = text.lastIndexOf('\n', start - 1) + 1
    val blank     = (lineStart until start).forall(i => isIndent(text.charAt(i))) &&
      (end == text.length || text.charAt(end) == '\n')
    if blank then
      lineStart
    else
      start

  /**
    * For `close` typed at `caret` on a line of only indent, the range to replace with
    * `indent + close`, where `indent` is the indent of the line with its opening bracket. When the
    * next line is that same closing bracket (as the editor inserted it), the range covers it, so
    * typing steps over it instead of adding a second one. Nothing changes inside a comment or a
    * string.
    */
  def closingIndent(
      text: String,
      caret: Int,
      close: Char,
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      pairs: Seq[ClosingPair]
  ): Option[(Int, Int, String)] =
    val lineStart = text.lastIndexOf('\n', caret - 1) + 1
    val current   = text.substring(lineStart, caret)
    val lineEnd   = caret == text.length || text.charAt(caret) == '\n'
    if current.isEmpty || !current.forall(isIndent) || !lineEnd then
      None
    else
      val line              = text.substring(0, lineStart).count(_ == '\n')
      val col               = caret - lineStart
      val inCommentOrString =
        line < tokens.size &&
          tokens(line).exists(t =>
            (t.kind == TokenKind.Comment || t.kind == TokenKind.String) && t.start < col &&
              col <= t.end
          )
      if inCommentOrString then
        None
      else
        pairs
          .find(p => p.close == close && p.open != p.close)
          .flatMap(p => BracketMatch.openerBefore(lines, tokens, line, p.open, close))
          .map((l, _) => lines(l).takeWhile(isIndent))
          .flatMap { indent =>
            val closed = s"\n${indent}${close}"
            if text.startsWith(closed, caret) then
              Some((lineStart, caret + closed.length, indent))
            else if indent != current then
              Some((lineStart, caret, indent))
            else
              None
          }

  end closingIndent

end AutoIndent
