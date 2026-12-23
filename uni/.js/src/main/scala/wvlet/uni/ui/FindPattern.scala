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

import scala.collection.mutable.ArrayBuffer
import scala.scalajs.js

/** How the find bar reads its query */
private[ui] case class FindOptions(
    matchCase: Boolean = false,
    wholeWord: Boolean = false,
    regex: Boolean = false
)

/** A match at columns `[start, end)` of a line */
private[ui] case class FindMatch(line: Int, start: Int, end: Int):
  def length: Int = end - start

/** A query of the find bar, matched within single lines */
private[ui] class FindPattern(global: js.RegExp, flags: String, options: FindOptions):
  // Matches only where `lastIndex` points
  private lazy val sticky = js.RegExp(global.source, flags.replace("g", "y"))

  /** The matches in a line, without overlaps. An empty match, as of `x*`, doesn't count. */
  def findIn(text: String, line: Int): Seq[FindMatch] =
    val out = ArrayBuffer.empty[FindMatch]
    global.lastIndex = 0
    var m = global.exec(text)
    while m != null do
      val start = m.index
      val end   = global.lastIndex
      if end == start then
        global.lastIndex = nextIndex(text, start)
      else
        out += FindMatch(line, start, end)
      m = global.exec(text)
    out.toSeq

  /** The text to put in place of a match: a regular expression expands `$1` and `$&` in `by` */
  def replacement(text: String, m: FindMatch, by: String): String =
    if options.regex then
      sticky.lastIndex = m.start
      val replaced = text.asInstanceOf[js.Dynamic].replace(sticky, by).asInstanceOf[String]
      replaced.substring(m.start, replaced.length - (text.length - m.end))
    else
      by

  // A match can't start between the halves of a character outside the BMP
  private def nextIndex(text: String, i: Int): Int =
    if i + 1 < text.length && text.charAt(i).isHighSurrogate && text.charAt(i + 1).isLowSurrogate
    then
      i + 2
    else
      i + 1

end FindPattern

private[ui] object FindPattern:
  private val special = "\\^$.*+?()[]{}|/"

  /** The text as a regular expression that matches only it */
  def quote(s: String): String = s.flatMap(c =>
    if special.contains(c) then
      s"\\${c}"
    else
      c.toString
  )

  /** A pattern for a query, or `None` when it is not a valid regular expression */
  def compile(query: String, options: FindOptions): Option[FindPattern] =
    val source =
      if options.regex then
        query
      else
        quote(query)
    val flags =
      if options.matchCase then
        "g"
      else
        "gi"
    // Unicode mode reads a character outside the BMP as one, but refuses some escapes such as `\-`
    Seq(s"${flags}u" -> "[\\p{L}\\p{Nd}_]", flags -> "[\\w\\u00c0-\\u024f]")
      .iterator
      .flatMap { (f, wordChar) =>
        // Check the query by itself, since `a)(b` would be valid inside a group
        regExp(source, f)
          .flatMap { plain =>
            if options.wholeWord then
              // Where a word doesn't go on: `\b` knows only ASCII letters
              val edge = s"(?:(?<!${wordChar})|(?!${wordChar}))"
              regExp(s"${edge}(?:${source})${edge}", f)
            else
              Some(plain)
          }
          .map(FindPattern(_, f, options))
      }
      .nextOption()

  private def regExp(source: String, flags: String): Option[js.RegExp] =
    try
      Some(js.RegExp(source, flags))
    catch
      case _: js.JavaScriptException =>
        None

end FindPattern
