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

import wvlet.uni.text.syntax.{Language, LineState, Token}

import scala.collection.mutable.ArrayBuffer

/**
  * The lines of a [[CodeEditor]]'s text with their tokens. An edit replaces the lines that differ,
  * and tokenizes on from them until the tokenizer's state matches what the old text had there. Long
  * runs, such as a new text or an opened block comment, are tokenized in slices.
  */
private[ui] class CodeLines:
  import CodeLines.*

  val lines  = ArrayBuffer.empty[String]
  val tokens = ArrayBuffer.empty[IndexedSeq[Token]]
  // The state each line starts in, and the state after the last line
  private val states             = ArrayBuffer(LineState.initial)
  private var language: Language = Language.plainText
  // Lines from `next` need tokens, at least up to `dirtyEnd`, then until a state matches
  private var next     = 0
  private var dirtyEnd = 0

  /** Some lines still have missing or old tokens */
  def pending: Boolean = next < lines.size

  def clear(): Unit =
    lines.clear()
    tokens.clear()
    states.clear()
    states += LineState.initial
    next = 0
    dirtyEnd = 0

  /** Replace the lines that differ from `t`, without tokenizing them; `None` when none differ */
  def update(t: String): Option[Change] =
    val updated = t.split("\n", -1)
    val oldLen  = lines.size
    var p       = 0
    while p < oldLen && p < updated.length && lines(p) == updated(p) do
      p += 1
    var s = 0
    while s < oldLen - p && s < updated.length - p &&
      lines(oldLen - 1 - s) == updated(updated.length - 1 - s)
    do
      s += 1
    val removed = oldLen - p - s
    val added   = updated.length - p - s
    if removed == 0 && added == 0 then
      None
    else
      val wasPending              = pending
      def shifted(line: Int): Int =
        if line >= p + removed then
          line + added - removed
        else if line > p then
          p + added
        else
          line
      val oldLines = lines.slice(p, p + removed).toIndexedSeq
      lines.patchInPlace(p, updated.slice(p, p + added), removed)
      tokens.patchInPlace(p, Seq.fill(added)(IndexedSeq.empty[Token]), removed)
      states.patchInPlace(p + 1, Seq.fill(added)(null: LineState), removed)
      if wasPending then
        dirtyEnd = math.max(p + added, math.max(shifted(dirtyEnd), shifted(next) + 1))
        next = math.min(p, next)
      else
        dirtyEnd = p + added
        next = p
      Some(Change(p, oldLines, added))

  end update

  def setLanguage(l: Language): Unit =
    language = l
    next = 0
    dirtyEnd = lines.size

  /** Tokenize the next slice, and return the lines that got new tokens */
  def tokenizeSlice(): Range = tokenizeUntil(next + sliceLines)

  /** Tokenize the first slice after a change of `changed` lines, a longer one for a new text */
  def tokenizeChanged(changed: Int): Range = tokenizeUntil(
    next + math.max(sliceLines, math.min(changed, firstSliceLines))
  )

  /** Tokenize up to and including `line`, and return the lines that got new tokens */
  def tokenizeThrough(line: Int): Range = tokenizeUntil(line + 1)

  /** The state `line` starts in, once the lines before it have tokens */
  def startState(line: Int): LineState = states(line)

  private def tokenizeUntil(until: Int): Range =
    val from    = next
    var i       = next
    var settled = false
    while !settled && i < until && i < lines.size do
      val lt = language.tokenizer.tokenizeLine(lines(i), states(i))
      settled = i + 1 >= dirtyEnd && states(i + 1) == lt.endState
      tokens(i) = lt.tokens
      states(i + 1) = lt.endState
      i += 1
    next =
      if settled then
        lines.size
      else
        math.max(next, i)
    from until i

end CodeLines

private[ui] object CodeLines:
  // Short enough that typing and scrolling go on between slices
  private val sliceLines      = 500
  private val firstSliceLines = 2000

  /** `oldLines`, which started at line `at`, became `added` new lines */
  case class Change(at: Int, oldLines: collection.IndexedSeq[String], added: Int):
    def removed: Int = oldLines.size

end CodeLines
