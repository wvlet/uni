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
package wvlet.uni.text.syntax

import wvlet.uni.log.Platform

/**
  * Pattern parts that repeat a group whose length varies, such as `(?:[^"\\]|\\.)*`.
  *
  * `java.util.regex` recurses once per repetition of such a group, so a string of a few thousand
  * characters could overflow the stack. It runs a possessive quantifier as a loop instead. Only use
  * these where giving a repetition back can never help the rest of the pattern to match, because
  * possessive quantifiers never do. The regex engines of Scala.js and Scala Native don't recurse,
  * and the latter has no possessive quantifiers.
  */
private[syntax] object Loops:
  private val possessive =
    if Platform.isScalaJVM then
      "+"
    else
      ""

  /** The quantifier for zero or more */
  val any: String = s"*${possessive}"

  /** The quantifier for one or more */
  val some: String = s"+${possessive}"

  /** The quantifier for `n` or more */
  def atLeast(n: Int): String = s"{${n},}${possessive}"

  /** A string with backslash escapes, up to its closing `quote`, which the pattern leaves out */
  def quoted(quote: Char): String = s"${quote}(?:[^${quote}\\\\]|\\\\.)${any}"

  /** A closed string that escapes `quote` by doubling it */
  def doubled(quote: Char): String = s"${quote}(?:[^${quote}]|${quote}${quote})${any}${quote}"

  /** [[doubled]], or without a closing quote, the text up to the last doubled one */
  def doubledOrOpen(quote: Char): String =
    val q    = quote
    val open =
      if Platform.isScalaJVM then
        // Without a closing quote, the last two quotes are the last doubled one
        s"${q}[\\s\\S]*${q}(?=${q})"
      else
        s"${q}[^${q}]*(?:${q}${q}[^${q}]*)*${q}"
    s"${doubled(q)}|${open}"

end Loops
