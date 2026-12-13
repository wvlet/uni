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

import org.scalajs.dom
import wvlet.uni.text.syntax.{CompletionItem, LanguageSupport, TokenKind}

import scala.scalajs.js

/** When typing a word opens the completion list, as Monaco's quick suggestions do */
private[ui] object SuggestWhileTyping:
  /** The pause after a keystroke before the list opens, so fast typing sends one request */
  val delayMillis: Double = 50

  // One per text area, so an editor needs no field for it
  private val byInput = js.Dynamic.newInstance(js.Dynamic.global.WeakMap)()

  def of(input: dom.html.TextArea): SuggestWhileTyping =
    val found = byInput.get(input)
    if js.isUndefined(found) then
      val s = SuggestWhileTyping(input)
      byInput.set(input, s.asInstanceOf[js.Any])
      s
    else
      found.asInstanceOf[SuggestWhileTyping]

  /**
    * The items to show for `word`: none when the only one is the word as typed, so Enter after a
    * finished word (such as `from`) starts a new line instead of accepting it
    */
  def unlessTyped(items: Seq[CompletionItem], word: String): Seq[CompletionItem] =
    if items.size == 1 && items.head.label == word then
      Seq.empty
    else
      items

  /**
    * The start of the word that ends at `caret`, when typing it may open the list: the word starts
    * with a letter or `_` (not a number) and the caret is at its end
    */
  def wordAt(text: String, caret: Int): Option[Int] =
    val atEnd = caret == text.length || !isWordChar(text.charAt(caret))
    if caret <= 0 || caret > text.length || !atEnd || !isWordChar(text.charAt(caret - 1)) then
      None
    else
      val start = wordStart(text, caret)
      val c     = text.charAt(start)
      if c.isLetter || c == '_' then
        Some(start)
      else
        None

end SuggestWhileTyping

/**
  * Opens a [[CodeEditor]]'s completion list after a pause in typing a word
  *
  * @param input
  *   the editor's text area
  */
private[ui] class SuggestWhileTyping(input: dom.html.TextArea):
  // The word whose list the user closed with Esc, by its start and text then; typing on in it
  // doesn't reopen the list
  private var dismissed = (-1, "")
  private var timer     = -1

  // Esc, another non-text key, or a click during the pause drops the pending open
  input.addEventListener(
    "keydown",
    (e: dom.KeyboardEvent) =>
      if e.key.length != 1 || e.ctrlKey || e.metaKey || e.altKey then
        cancel()
  )

  input.addEventListener("mousedown", (_: dom.MouseEvent) => cancel())

  /** The list opened another way, as by Ctrl-Space: drop the pending open */
  def cancel(): Unit = dom.window.clearTimeout(timer)

  /** The user closed the list of the word at `start` */
  def dismiss(start: Int): Unit =
    dismissed = (start, input.value.substring(start, input.selectionStart))

  private def inDismissedWord(start: Int, caret: Int): Boolean =
    start == dismissed._1 && input.value.substring(start, caret).startsWith(dismissed._2)

  /**
    * After typed text, call `open` after a pause when the caret still ends a word outside strings
    * and comments, and the language wants it
    */
  def typed(support: LanguageSupport, inside: (Int, TokenKind) => Boolean, open: () => Unit): Unit =
    dom.window.clearTimeout(timer)
    def ready: Boolean =
      val caret = input.selectionStart
      (support ne LanguageSupport.empty) && support.suggestWhileTyping &&
      input.selectionEnd == caret && dom.document.activeElement == input &&
      SuggestWhileTyping.wordAt(input.value, caret).exists(!inDismissedWord(_, caret)) &&
      !inside(caret, TokenKind.String) && !inside(caret, TokenKind.Comment)
    if ready then
      timer = dom
        .window
        .setTimeout(
          () =>
            if ready then
              open(),
          SuggestWhileTyping.delayMillis
        )

end SuggestWhileTyping
