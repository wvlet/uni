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
package wvlet.uni.text.markdown

import scala.collection.mutable

/**
  * Turns straight quotes, `--`, `---`, and `...` in text into curly quotes, dashes, and ellipses,
  * by the rules of the CommonMark reference implementations. Code, URLs, and escaped characters
  * keep their text, and each node keeps its source.
  */
private[markdown] object SmartPunctuation:
  def apply(inlines: Seq[Inline]): Seq[Inline] =
    val flow = Flow()
    flow.add(inlines)
    flow.convert()
    flow.rebuild(inlines)

  // The characters of the text in reading order, and what replaces each of them
  private class Flow:
    private val chars       = StringBuilder()
    private val convertible = mutable.ArrayBuffer.empty[Boolean]
    private val replaced    = mutable.Map.empty[Int, String]
    private var at          = 0

    private def addAll(s: String, eligible: Int => Boolean): Unit =
      chars.append(s)
      s.indices.foreach(i => convertible += eligible(i))

    def add(inlines: Seq[Inline]): Unit = inlines.foreach {
      case Inline.Text(t, src) =>
        val literal = literals(t, src.raw)
        addAll(t, i => !literal(i))
      case Inline.Emphasis(c, _) =>
        add(c)
      case Inline.Strong(c, _) =>
        add(c)
      case Inline.Strikethrough(c, _) =>
        add(c)
      case l: Inline.Link =>
        if isAutolink(l) then
          addAll(Inline.plainText(l.children), _ => false)
        else
          add(l.children)
      case Inline.SoftBreak(_) | Inline.HardBreak(_) =>
        addAll("\n", _ => false)
      case i =>
        // One character for the node, as the source starts with next to a quote
        val c =
          i match
            case Inline.FootnoteReference(_, _) =>
              "["
            case Inline.Image(_, _, _, _) =>
              "!"
            case _ =>
              "x"
        addAll(c, _ => false)
    }

    def rebuild(inlines: Seq[Inline]): Seq[Inline] = inlines.map {
      case x: Inline.Text =>
        val from = at
        at += x.text.length
        if (from until at).exists(replaced.contains) then
          x.copy(text =
            (from until at).map(i => replaced.getOrElse(i, chars.charAt(i).toString)).mkString
          )
        else
          x
      case x: Inline.Emphasis =>
        x.copy(children = rebuild(x.children))
      case x: Inline.Strong =>
        x.copy(children = rebuild(x.children))
      case x: Inline.Strikethrough =>
        x.copy(children = rebuild(x.children))
      case x: Inline.Link =>
        if isAutolink(x) then
          at += Inline.plainText(x.children).length
          x
        else
          x.copy(children = rebuild(x.children))
      case x =>
        at += 1
        x
    }

    def convert(): Unit =
      val text = chars.result()
      // Quotes that may still open a quotation
      val openers = Map('"' -> mutable.Stack.empty[Int], '\'' -> mutable.Stack.empty[Int])
      var i       = 0
      while i < chars.length do
        val c   = chars.charAt(i)
        var end = i + 1
        if convertible(i) then
          c match
            case '"' | '\'' =>
              quote(text, i, c, openers(c))
            case '-' =>
              while end < chars.length && chars.charAt(end) == '-' && convertible(end) do
                end += 1
              if end - i >= 2 then
                replace(i, end, dashes(end - i))
            case '.'
                if (i + 1 to i + 2).forall(j =>
                  j < chars.length && chars.charAt(j) == '.' && convertible(j)
                ) =>
              end = i + 3
              replace(i, end, "\u2026")
            case _ =>
        i = end

    private def replace(from: Int, until: Int, by: String): Unit =
      replaced(from) = by
      (from + 1 until until).foreach(replaced(_) = "")

    private def quote(text: String, i: Int, c: Char, openers: mutable.Stack[Int]): Unit =
      val before =
        if i == 0 then
          '\n'.toInt
        else
          text.codePointBefore(i)
      val after =
        if i + 1 >= text.length then
          '\n'.toInt
        else
          text.codePointAt(i + 1)
      import MarkdownText.{isUnicodePunctuation, isUnicodeWhitespace}
      val leftFlanking =
        !isUnicodeWhitespace(after) && (
          !isUnicodePunctuation(after) || isUnicodeWhitespace(before) ||
            isUnicodePunctuation(before)
        )
      val rightFlanking =
        !isUnicodeWhitespace(before) && (
          !isUnicodePunctuation(before) || isUnicodeWhitespace(after) || isUnicodePunctuation(after)
        )
      val (open, close) =
        if c == '"' then
          ("\u201c", "\u201d")
        else
          ("\u2018", "\u2019")
      if rightFlanking then
        replaced(i) = close
        // The apostrophe of `don't` ends no quotation
        val inWord =
          c == '\'' && Character.isLetterOrDigit(before) && Character.isLetterOrDigit(after)
        if openers.nonEmpty && !inWord then
          replaced(openers.pop()) = open
      else if leftFlanking && before != ']' && before != ')' then
        openers.push(i)
        // An apostrophe unless a closing quote follows, as in `'90s`
        replaced(i) =
          if c == '"' then
            open
          else
            close
      else
        replaced(i) =
          if c == '"' && leftFlanking then
            open
          else
            close

    end quote

  end Flow

  /** Em dashes for `---` and en dashes for `--`, mixed only when the length needs both */
  private def dashes(n: Int): String =
    val (em, en) =
      if n % 3 == 0 then
        (n / 3, 0)
      else if n % 2 == 0 then
        (0, n / 2)
      else if n % 3 == 2 then
        ((n - 2) / 3, 1)
      else
        ((n - 4) / 3, 2)
    "\u2014" * em + "\u2013" * en

  private def isAutolink(l: Inline.Link): Boolean = !l.source.raw.startsWith("[")

  /** Which characters of the text were escaped or written as an entity, by its source */
  private def literals(text: String, raw: String): Int => Boolean =
    if raw == text then
      _ => false
    else
      val out = Array.fill(text.length)(false)
      var i   = 0
      var j   = 0
      while i < text.length && j < raw.length do
        val c = raw.charAt(j)
        if c == '\\' && j + 1 < raw.length && MarkdownText.isAsciiPunctuation(raw.charAt(j + 1))
        then
          out(i) = true
          i += 1
          j += 2
        else if c == '&' then
          MarkdownText.decodeEntity(raw, j) match
            case Some((s, end)) =>
              (i until math.min(i + s.length, text.length)).foreach(out(_) = true)
              i += s.length
              j = end
            case None =>
              i += 1
              j += 1
        else
          i += 1
          j += 1
      if i == text.length && j == raw.length then
        out(_)
      else
        // The source is unknown, so any character may have been escaped
        _ => true

end SmartPunctuation
