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

import wvlet.uni.text.syntax.CompletionItem

/** When typing a word opens the completion list, as Monaco's quick suggestions do */
private[ui] object SuggestWhileTyping:
  /** The pause after a keystroke before the list opens, so fast typing sends one request */
  val delayMillis: Double = 50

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
