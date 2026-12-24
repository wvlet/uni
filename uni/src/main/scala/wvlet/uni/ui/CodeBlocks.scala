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

import wvlet.uni.text.syntax.{ClosingPair, LineState, Token, TokenKind}

import scala.collection.mutable.ArrayBuffer

/** A block of code that can be closed: line `line` stays, and the lines after it to `end` hide */
private[ui] case class CodeBlock(line: Int, end: Int):
  def hides(l: Int): Boolean = line < l && l <= end

/**
  * Finds the blocks of a tokenized text: the lines between a bracket and its partner, and the lines
  * indented deeper than the line before them. Takes time linear in the text.
  */
private[ui] object CodeBlocks:
  private val tabWidth = 4

  /**
    * The blocks in line order, the longest one for each first line
    *
    * @param startState
    *   the tokenizer state a line starts in
    */
  def find(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      startState: Int => LineState,
      closingPairs: Seq[ClosingPair]
  ): IndexedSeq[CodeBlock] =
    val ends = new Array[Int](lines.size)
    findBrackets(lines, tokens, closingPairs.filter(p => p.open != p.close), ends)
    findIndents(lines, tokens, startState, ends)
    val blocks = IndexedSeq.newBuilder[CodeBlock]
    for i <- ends.indices do
      if ends(i) > i then
        blocks += CodeBlock(i, ends(i))
    blocks.result()

  private def findBrackets(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      pairs: Seq[ClosingPair],
      ends: Array[Int]
  ): Unit =
    if pairs.nonEmpty then
      val opens  = pairs.map(_.open).mkString
      val closes = pairs.map(_.close).mkString
      // Open brackets, as indexes in `opens`, with their lines
      val kinds     = ArrayBuffer.empty[Int]
      val openLines = ArrayBuffer.empty[Int]
      // Open brackets of each kind, so a stray closing bracket is skipped without a search
      val counts = new Array[Int](pairs.size)
      for i <- lines.indices do
        val line = lines(i)
        val ts   = tokens(i)
        var t    = 0
        var c    = 0
        while c < line.length do
          while t < ts.size && ts(t).end <= c do
            t += 1
          if t < ts.size && ts(t).start <= c && isLiteral(ts(t)) then
            c = ts(t).end
          else
            val ch   = line.charAt(c)
            val open = opens.indexOf(ch)
            if open >= 0 then
              kinds += open
              openLines += i
              counts(open) += 1
            else
              val close = closes.indexOf(ch)
              if close >= 0 && counts(close) > 0 then
                // Brackets opened after its partner were never closed
                var kind = -1
                var from = i
                while kind != close do
                  kind = kinds.remove(kinds.size - 1)
                  from = openLines.remove(openLines.size - 1)
                  counts(kind) -= 1
                ends(from) = math.max(ends(from), i - 1)
            c += 1

  end findBrackets

  private def findIndents(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      startState: Int => LineState,
      ends: Array[Int]
  ): Unit =
    // Lines that a deeper line would be inside, with their increasing indents
    val open    = ArrayBuffer.empty[Int]
    val indents = ArrayBuffer.empty[Int]
    // The last line that isn't blank
    var last = -1
    // The state and indent of the last line that doesn't start inside a string or comment
    var codeState  = LineState.initial
    var codeIndent = 0
    var codeLine   = -1
    for i <- lines.indices do
      val spaces = indentOf(lines(i))
      if spaces >= 0 then
        val state     = startState(i)
        val inLiteral =
          last >= 0 && state.stack.size > codeState.stack.size &&
            (last > codeLine || startsInLiteral(tokens(last), tokens(i)))
        val indent =
          if inLiteral then
            // Its spaces are text: all lines of a string or comment are inside the first one
            codeIndent + 1
          else
            codeState = state
            codeIndent = spaces
            codeLine = i
            spaces
        while indents.nonEmpty && indents.last >= indent do
          val from = open.remove(open.size - 1)
          indents.remove(indents.size - 1)
          ends(from) = math.max(ends(from), last)
        open += i
        indents += indent
        last = i
    end for
    open.foreach(from => ends(from) = math.max(ends(from), last))

  end findIndents

  /**
    * Whether `line` starts inside a string or comment that `before` opened, when it starts in a
    * deeper state. The states alone also differ after a YAML value or a `<script>` tag. An
    * interpolation may end `before` or start `line`.
    */
  private def startsInLiteral(before: IndexedSeq[Token], line: IndexedSeq[Token]): Boolean = line
    .headOption
    .filter(_.start == 0)
    .exists { t =>
      def ends(kind: TokenKind) = before.lastOption.exists(_.kind == kind)
      t.kind match
        case TokenKind.Comment =>
          ends(TokenKind.Comment)
        case TokenKind.String =>
          before.exists(_.kind == TokenKind.String)
        case _ =>
          ends(TokenKind.String)
    }

  /** The columns before the text of a line, or -1 for a blank line */
  private def indentOf(line: String): Int =
    var i   = 0
    var col = 0
    while i < line.length && line.charAt(i).isWhitespace do
      col += (
        if line.charAt(i) == '\t' then
          tabWidth - col % tabWidth
        else
          1
      )
      i += 1
    if i < line.length then
      col
    else
      -1

  private def isLiteral(t: Token): Boolean =
    t.kind == TokenKind.String || t.kind == TokenKind.Comment

end CodeBlocks
