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

import wvlet.uni.rx.Rx

/**
  * What a completion item is, numbered as LSP's `CompletionItemKind`, so items from a language
  * server or a compiler that speaks LSP map with [[CompletionKind.fromLsp]]
  */
enum CompletionKind(val lsp: Int):
  case Text          extends CompletionKind(1)
  case Method        extends CompletionKind(2)
  case Function      extends CompletionKind(3)
  case Constructor   extends CompletionKind(4)
  case Field         extends CompletionKind(5)
  case Variable      extends CompletionKind(6)
  case Class         extends CompletionKind(7)
  case Interface     extends CompletionKind(8)
  case Module        extends CompletionKind(9)
  case Property      extends CompletionKind(10)
  case Unit          extends CompletionKind(11)
  case Value         extends CompletionKind(12)
  case Enum          extends CompletionKind(13)
  case Keyword       extends CompletionKind(14)
  case Snippet       extends CompletionKind(15)
  case Color         extends CompletionKind(16)
  case File          extends CompletionKind(17)
  case Reference     extends CompletionKind(18)
  case Folder        extends CompletionKind(19)
  case EnumMember    extends CompletionKind(20)
  case Constant      extends CompletionKind(21)
  case Struct        extends CompletionKind(22)
  case Event         extends CompletionKind(23)
  case Operator      extends CompletionKind(24)
  case TypeParameter extends CompletionKind(25)

  /** A two-letter tag shown before an item's label, such as `fn` or `kw` */
  def tag: String =
    this match
      case Function | Method | Constructor =>
        "fn"
      case Keyword =>
        "kw"
      case _ =>
        toString.take(2).toLowerCase

  /** The kebab-case name, used in the CSS modifier `uni-code-completion-kind--<cssName>` */
  def cssName: String = toString.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase

end CompletionKind

object CompletionKind:
  private lazy val byLsp: Map[Int, CompletionKind] = values.map(k => k.lsp -> k).toMap

  /** The kind of an LSP `CompletionItemKind` number, or `Text` for an unknown number */
  def fromLsp(n: Int): CompletionKind = byLsp.getOrElse(n, Text)

/**
  * An entry of the completion list
  *
  * @param label
  *   the text shown in the list, and matched against the word at the cursor
  * @param kind
  *   shown as a short tag before the label
  * @param detail
  *   shown after the label, such as a function's signature
  * @param insertText
  *   the text that replaces the word at the cursor, by default the label. `$0` marks where the
  *   cursor goes, so `count($0)` leaves it inside the parentheses.
  */
case class CompletionItem(
    label: String,
    kind: CompletionKind = CompletionKind.Text,
    detail: String = "",
    insertText: Option[String] = None
):
  def withKind(k: CompletionKind): CompletionItem = copy(kind = k)
  def withDetail(d: String): CompletionItem       = copy(detail = d)
  def withInsertText(t: String): CompletionItem   = copy(insertText = Some(t))
  def noInsertText(): CompletionItem              = copy(insertText = None)
  private[uni] def textToInsert: String           = insertText.getOrElse(label)

object CompletionItem:
  /**
    * Split a snippet at its `$0` placeholder into the text and the cursor's offset in it. Without a
    * placeholder the cursor goes to the end. `$$` stands for a literal `$`.
    */
  def expandSnippet(snippet: String): (String, Int) =
    val sb     = StringBuilder()
    var cursor = -1
    var i      = 0
    while i < snippet.length do
      val c = snippet.charAt(i)
      if c == '$' && i + 1 < snippet.length && snippet.charAt(i + 1) == '0' && cursor < 0 then
        cursor = sb.length
        i += 2
      else if c == '$' && i + 1 < snippet.length && snippet.charAt(i + 1) == '$' then
        sb.append('$')
        i += 2
      else
        sb.append(c)
        i += 1
    val text = sb.toString
    (
      text,
      if cursor < 0 then
        text.length
      else
        cursor
    )

  /**
    * The items whose label starts with `word`, ignoring case, in their given order. An empty word
    * keeps every item.
    */
  def filter(items: Seq[CompletionItem], word: String): Seq[CompletionItem] =
    if word.isEmpty then
      items
    else
      items.filter(_.label.regionMatches(true, 0, word, 0, word.length))

end CompletionItem

/**
  * A range of the text, from `start` (inclusive) to `end` (exclusive), in 0-origin UTF-16 offsets
  */
case class TextRange(start: Int, end: Int)

/**
  * What a hover shows
  *
  * @param markdown
  *   the content, rendered as Markdown with raw HTML off
  * @param range
  *   the text the content describes, where the card is anchored; without it the card is anchored at
  *   the pointer's character
  */
case class HoverInfo(markdown: String, range: Option[TextRange] = None):
  def withRange(start: Int, end: Int): HoverInfo = copy(range = Some(TextRange(start, end)))
  def noRange(): HoverInfo                       = copy(range = None)

/**
  * Completion and hover for a language, attached with [[Language.withSupport]]. Both take the whole
  * text and a 0-origin UTF-16 offset of the cursor or the pointer, and return an `Rx`, so an answer
  * can come later, such as from a compiler running in a worker. An editor uses the latest value and
  * ignores the answer of a request it no longer needs.
  *
  * {{{
  *   val support = new LanguageSupport:
  *     override def triggerCharacters = Set('.')
  *     override def complete(text: String, offset: Int) =
  *       Rx.const(Seq(CompletionItem("count", CompletionKind.Function, "(x)", Some("count($0)"))))
  *   Language.sql.withSupport(support)
  * }}}
  */
trait LanguageSupport:
  /** Characters that open the completion list when typed, such as `.` */
  def triggerCharacters: Set[Char] = Set.empty

  /**
    * Open the completion list when the user pauses while typing a word, as Monaco does. Turn it off
    * when `complete` is too slow to run for every word.
    */
  def suggestWhileTyping: Boolean = true

  /**
    * The completion items at `offset`, best first. The editor shows them in this order, narrowed to
    * the labels that start with the word before the cursor.
    */
  def complete(text: String, offset: Int): Rx[Seq[CompletionItem]] = Rx.const(Seq.empty)

  /** What to show for the text at `offset`, or `None` */
  def hover(text: String, offset: Int): Rx[Option[HoverInfo]] = Rx.const(None)

object LanguageSupport:
  /** No completion and no hover */
  val empty: LanguageSupport = new LanguageSupport {}
