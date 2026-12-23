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
  * A footnote that the text refers to
  *
  * @param number
  *   its number, from 1, in the order of first references
  * @param references
  *   how many times the document refers to it
  */
case class Footnote(number: Int, definition: Block.FootnoteDefinition, references: Int):
  /** Does `[^label]` refer to this footnote? Labels ignore case, as link labels do. */
  def matches(label: String): Boolean = Footnote.key(label) == Footnote.key(definition.label)

object Footnote:
  private[markdown] def key(label: String): String = MarkdownText.normalizeLabel(label)

  /** The definitions in the blocks, by key; the first one with a label counts */
  private[markdown] def definitions(blocks: Seq[Block]): Map[String, Block.FootnoteDefinition] =
    val found                       = mutable.LinkedHashMap.empty[String, Block.FootnoteDefinition]
    def visit(bs: Seq[Block]): Unit = bs.foreach {
      case d: Block.FootnoteDefinition =>
        found.getOrElseUpdate(key(d.label), d)
        visit(d.blocks)
      case Block.BlockQuote(children, _) =>
        visit(children)
      case Block.ListBlock(_, _, _, items, _) =>
        items.foreach(i => visit(i.blocks))
      case _ =>
    }
    visit(blocks)
    found.toMap

  private[markdown] def collect(blocks: Seq[Block]): Seq[Footnote] =
    val defined = definitions(blocks)
    if defined.isEmpty then
      Nil
    else
      // In the order of first references: the text, then each footnote's own text
      val counts                         = mutable.LinkedHashMap.empty[String, Int]
      val order                          = mutable.ArrayBuffer.empty[String]
      def inlines(xs: Seq[Inline]): Unit = xs.foreach {
        case Inline.FootnoteReference(label, _) =>
          val k = key(label)
          if defined.contains(k) then
            if !counts.contains(k) then
              order += k
            counts(k) = counts.getOrElse(k, 0) + 1
        case Inline.Emphasis(c, _) =>
          inlines(c)
        case Inline.Strong(c, _) =>
          inlines(c)
        case Inline.Strikethrough(c, _) =>
          inlines(c)
        case Inline.Link(_, _, c, _) =>
          inlines(c)
        case _ =>
      }
      def visit(bs: Seq[Block]): Unit = bs.foreach {
        case Block.Paragraph(in, _) =>
          inlines(in)
        case Block.Heading(_, in, _) =>
          inlines(in)
        case Block.BlockQuote(children, _) =>
          visit(children)
        case Block.ListBlock(_, _, _, items, _) =>
          items.foreach(i => visit(i.blocks))
        case Block.Table(header, _, rows, _) =>
          header.foreach(inlines)
          rows.foreach(_.foreach(inlines))
        case _ =>
      }
      visit(blocks)
      var i = 0
      while i < order.size do
        visit(defined(order(i)).blocks)
        i += 1
      order.toSeq.zipWithIndex.map((k, n) => Footnote(n + 1, defined(k), counts(k)))
    end if

  end collect

end Footnote
