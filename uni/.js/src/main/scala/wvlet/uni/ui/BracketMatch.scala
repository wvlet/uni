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

import wvlet.uni.text.syntax.{ClosingPair, Token, TokenKind}

/**
  * Finds the bracket next to a caret and its partner in tokenized lines. Brackets inside String and
  * Comment tokens don't pair.
  */
private[ui] object BracketMatch:
  private val maxScan = 10000

  /**
    * The bracket just before or after (`line`, `col`) and its partner, as (line, column) pairs,
    * searching at most 10,000 characters away
    */
  def find(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      line: Int,
      col: Int,
      closingPairs: Seq[ClosingPair]
  ): Option[((Int, Int), (Int, Int))] =
    val pairs = closingPairs.filter(p => p.open != p.close)
    if line >= lines.size || pairs.isEmpty then
      None
    else
      Seq(col - 1, col)
        .iterator
        .filter(c => c >= 0 && c < lines(line).length && pairsAt(tokens, line, c))
        .flatMap { c =>
          val ch = lines(line).charAt(c)
          pairs
            .find(_.open == ch)
            .map(p => scan(lines, tokens, line, c, p.open, p.close, forward = true))
            .orElse(
              pairs
                .find(_.close == ch)
                .map(p => scan(lines, tokens, line, c, p.close, p.open, forward = false))
            )
            .flatten
            .map(other => ((line, c), other))
        }
        .nextOption()
    end if

  end find

  /** The unmatched `open` before the start of `line`, for a `close` typed there */
  def openerBefore(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      line: Int,
      open: Char,
      close: Char
  ): Option[(Int, Int)] =
    if line >= lines.size then
      None
    else
      scan(lines, tokens, line, 0, close, open, forward = false)

  private def pairsAt(tokens: collection.IndexedSeq[IndexedSeq[Token]], l: Int, c: Int): Boolean =
    l >= tokens.size ||
      !tokens(l).exists(t =>
        t.start <= c && c < t.end && (t.kind == TokenKind.String || t.kind == TokenKind.Comment)
      )

  private def scan(
      lines: collection.IndexedSeq[String],
      tokens: collection.IndexedSeq[IndexedSeq[Token]],
      line: Int,
      c0: Int,
      self: Char,
      partner: Char,
      forward: Boolean
  ): Option[(Int, Int)] =
    var l     = line
    var c     = c0
    var depth = 0
    var steps = 0
    var found = Option.empty[(Int, Int)]
    while found.isEmpty && steps < maxScan && l >= 0 && l < lines.size do
      if forward then
        c += 1
        while l < lines.size && c >= lines(l).length do
          l += 1
          c = 0
      else
        c -= 1
        while l >= 0 && c < 0 do
          l -= 1
          if l >= 0 then
            c = lines(l).length - 1
      if l >= 0 && l < lines.size then
        val ch = lines(l).charAt(c)
        if (ch == self || ch == partner) && pairsAt(tokens, l, c) then
          if ch == self then
            depth += 1
          else if depth == 0 then
            found = Some((l, c))
          else
            depth -= 1
      steps += 1
    found

  end scan

end BracketMatch
