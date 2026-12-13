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

import org.scalajs.dom

import scala.collection.mutable.ArrayBuffer
import scala.scalajs.js

/**
  * Puts the selection back after the browser undoes or redoes an editing helper's change. The
  * browser leaves the changed range selected; this restores the selection from before the change on
  * undo, and from after it on redo.
  *
  * A step applies only when the text before and after the undo or redo is the text the helper left
  * and found, so the browser's own steps (typing) pass through unchanged.
  */
private[ui] class UndoCaret:
  import UndoCaret.*

  private val undoSteps = ArrayBuffer.empty[Step]
  private val redoSteps = ArrayBuffer.empty[Step]
  // The text as of the last input event or recorded change. An app write doesn't update it, which
  // only makes the next undo leave the browser's selection.
  private var last: String = null

  /** A helper replaced the text `before` (selection `selBefore`) with `after` (`selAfter`) */
  def recorded(before: String, selBefore: (Int, Int), after: String, selAfter: (Int, Int)): Unit =
    undoSteps += Step(keyOf(before), keyOf(after), selBefore, selAfter)
    if undoSteps.size > maxSteps then
      undoSteps.remove(0)
    redoSteps.clear()
    last = after

  /** The undo history was reset, as when the value is set without an editing command */
  def reset(value: String): Unit =
    undoSteps.clear()
    redoSteps.clear()
    last = value

  /** Restore the selection when this input event undid or redid a recorded step */
  def onInput(input: dom.html.TextArea, e: dom.Event): Unit =
    val prev = last
    last = input.value
    inputTypeOf(e) match
      case "historyUndo" =>
        move(undoSteps, redoSteps, prev, input.value, undo = true).foreach(s =>
          input.setSelectionRange(s.selBefore._1, s.selBefore._2)
        )
      case "historyRedo" =>
        move(redoSteps, undoSteps, prev, input.value, undo = false).foreach(s =>
          input.setSelectionRange(s.selAfter._1, s.selAfter._2)
        )
      case _ =>
        // A new edit ends the redo history, as it does in the browser
        redoSteps.clear()

  private def move(
      from: ArrayBuffer[Step],
      to: ArrayBuffer[Step],
      prev: String,
      now: String,
      undo: Boolean
  ): Option[Step] = from
    .lastOption
    .filter { s =>
      val (was, is) =
        if undo then
          (s.after, s.before)
        else
          (s.before, s.after)
      prev != null && keyOf(prev) == was && keyOf(now) == is
    }
    .map { s =>
      from.remove(from.size - 1)
      to += s
      s
    }

end UndoCaret

private[ui] object UndoCaret:
  private val maxSteps = 200

  // The length and hash of a text, so steps don't keep copies of large texts
  private case class Key(length: Int, hash: Int)

  private case class Step(before: Key, after: Key, selBefore: (Int, Int), selAfter: (Int, Int))

  private def keyOf(s: String): Key = Key(s.length, s.hashCode)

  private def inputTypeOf(e: dom.Event): String =
    val t = e.asInstanceOf[js.Dynamic].inputType
    if js.isUndefined(t) || t == null then
      ""
    else
      t.toString

end UndoCaret
