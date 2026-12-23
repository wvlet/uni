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

/**
  * What a span of source text is, for coloring. Every language maps its tokens to these kinds, so
  * one color theme fits all languages. `cssName` names the CSS class `uni-code-<cssName>`.
  */
enum TokenKind(val cssName: String):
  case Text        extends TokenKind("text")
  case Keyword     extends TokenKind("keyword")
  case Identifier  extends TokenKind("identifier")
  case Type        extends TokenKind("type")
  case Function    extends TokenKind("function")
  case Variable    extends TokenKind("variable")
  case Property    extends TokenKind("property")
  case Constant    extends TokenKind("constant")
  case String      extends TokenKind("string")
  case Number      extends TokenKind("number")
  case Comment     extends TokenKind("comment")
  case Operator    extends TokenKind("operator")
  case Punctuation extends TokenKind("punctuation")
  case Tag         extends TokenKind("tag")
  case Invalid     extends TokenKind("invalid")

/**
  * A span of one line, from `start` (inclusive) to `end` (exclusive), in UTF-16 code units
  */
case class Token(start: Int, end: Int, kind: TokenKind):
  def length: Int = end - start

/**
  * The tokenizer state at a line boundary: the stack of open states (innermost first), such as
  * `List("comment", "root")` inside a block comment. Two equal states tokenize the next line the
  * same way, which lets an editor stop re-coloring once an edit no longer changes the state.
  */
case class LineState(stack: List[String]):
  def top: String                    = stack.headOption.getOrElse(LineState.root)
  def push(state: String): LineState = LineState(state :: stack)
  def pop: LineState                 =
    stack match
      case _ :: (rest @ (_ :: _)) =>
        LineState(rest)
      case _ =>
        this

object LineState:
  val root: String       = "root"
  val initial: LineState = LineState(List(root))

/**
  * The tokens of one line and the state the next line starts in
  */
case class LineTokens(tokens: IndexedSeq[Token], endState: LineState)

/**
  * Splits source text into colored tokens, one line at a time. A line's tokens depend only on the
  * line and the state it starts in, so an editor re-tokenizes only the lines an edit touches.
  */
trait Tokenizer:
  def tokenizeLine(line: String, state: LineState): LineTokens

  /** The language of a line starting in `state` when it is embedded, as CSS in `<style>` */
  private[uni] def embeddedLanguage(state: LineState): Option[Language] = None

  /** Tokenize every line of `text`, which is split at `\n` */
  def tokenizeAll(text: String): IndexedSeq[IndexedSeq[Token]] =
    var state = LineState.initial
    text
      .split("\n", -1)
      .toIndexedSeq
      .map { line =>
        val lt = tokenizeLine(line, state)
        state = lt.endState
        lt.tokens
      }

object Tokenizer:
  /** Colors nothing: the whole line is one text token */
  val plain: Tokenizer =
    (line: String, state: LineState) =>
      LineTokens(
        if line.isEmpty then
          IndexedSeq.empty
        else
          IndexedSeq(Token(0, line.length, TokenKind.Text))
        ,
        state
      )
