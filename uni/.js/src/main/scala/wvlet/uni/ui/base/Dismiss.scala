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
package wvlet.uni.ui.base

import org.scalajs.dom
import wvlet.uni.dom.{AnyRealm, Keyboard}
import wvlet.uni.rx.Cancelable
import wvlet.uni.ui.{ChangeCause, ChangeReason, ChangeSource}

import scala.collection.mutable.ArrayBuffer
import scala.scalajs.js

/**
  * One open overlay, as [[Dismiss]] sees it.
  *
  * @param inside
  *   the elements that count as inside the overlay: its content, and usually its trigger, so that
  *   clicking the trigger toggles the overlay instead of dismissing and reopening it
  * @param modal
  *   true for a dialog: a click outside it never reaches the overlays below
  * @param dismissOnOutside
  *   whether a pointer press outside the overlay dismisses it
  * @param onDismiss
  *   closes the overlay, for example `() => open := false`
  * @param escapeFromInside
  *   whether Escape dismisses the overlay only while focus is inside it, for a dialog rendered in
  *   place, which leaves the rest of the page live
  */
class DismissLayer(
    val inside: () => Seq[dom.Element],
    val modal: Boolean,
    val dismissOnOutside: Boolean,
    val onDismiss: () => Unit,
    val escapeFromInside: Boolean = false
):
  def contains(target: dom.Node): Boolean = inside().exists(_.contains(target))

/**
  * Dismisses overlays on Escape or a pointer press outside them. Open overlays form a stack, so
  * nested ones (a menu inside a dialog) close from the top:
  *
  *   - Escape dismisses only the topmost overlay.
  *   - A press outside dismisses each non-modal overlay from the top until one contains the target.
  *     A modal overlay (a dialog) stops the walk, so a click on its backdrop never closes what lies
  *     beneath it. It ignores presses in other windows, which it doesn't block.
  *   - When an overlay leaves the stack, the overlays opened from inside it (a popover whose
  *     trigger is in a dialog) are dismissed too, with [[ChangeReason.ParentClose]].
  *
  * {{{
  *   val layer = Dismiss.push(DismissLayer(() => Seq(content, trigger), modal = false,
  *     dismissOnOutside = true, () => open := false))
  *   // when the overlay closes:
  *   layer.cancel
  * }}}
  */
object Dismiss:
  private val layers = ArrayBuffer.empty[DismissLayer]

  // The documents listened on: the page's, and each one an open layer is in, such as the window a
  // Dock panel was detached into
  private val listeners = ArrayBuffer.empty[(dom.Document, Cancelable)]

  private def documentOf(layer: DismissLayer): dom.Document =
    layer.inside().headOption.fold(dom.document)(AnyRealm.documentOf)

  private def syncListeners(): Unit =
    val wanted: Seq[dom.Document] =
      if layers.isEmpty then
        Seq.empty
      else
        (dom.document +: layers.toSeq.map(documentOf)).foldLeft(Seq.empty[dom.Document]) {
          (seen, d) =>
            if seen.exists(_ eq d) then
              seen
            else
              seen :+ d
        }
    listeners
      .filterNot((d, _) => wanted.exists(_ eq d))
      .toList
      .foreach { entry =>
        entry._2.cancel
        listeners -= entry
      }
    wanted.filterNot(d => listeners.exists(_._1 eq d)).foreach(d => listeners += (d -> install(d)))

  /** Add an open overlay on top of the stack. Cancel the result when the overlay closes. */
  def push(layer: DismissLayer): Cancelable =
    layers += layer
    syncListeners()
    Cancelable { () =>
      val nested = nestedIn(layer)
      layers -= layer
      syncListeners()
      // Close what was opened from inside this overlay, from the top. Each one goes through its
      // own onChange, and closing it removes it from the stack
      if nested.nonEmpty then
        val cause = ChangeCause(ChangeReason.ParentClose, ChangeCause.current.source)
        nested
          .reverseIterator
          .foreach { n =>
            if layers.contains(n) then
              ChangeCause.during(cause)(n.onDismiss())
          }
    }

  // The layers above `layer` opened from inside it, directly or through another nested layer
  private def nestedIn(layer: DismissLayer): Seq[DismissLayer] =
    val idx = layers.indexOf(layer)
    if idx < 0 then
      Seq.empty
    else
      val parents = ArrayBuffer(layer)
      val nested  = ArrayBuffer.empty[DismissLayer]
      layers
        .drop(idx + 1)
        .foreach { l =>
          if l.inside().exists(e => parents.exists(_.contains(e))) then
            parents += l
            nested += l
        }
      nested.toSeq

  /** The topmost open overlay. */
  def top: Option[DismissLayer] = layers.lastOption

  /** True when `layer` is the topmost open overlay. */
  def isTop(layer: DismissLayer): Boolean = layers.lastOption.contains(layer)

  private def onKeyDown(doc: dom.Document, e: dom.KeyboardEvent): Unit =
    if e.key == "Escape" && !e.defaultPrevented && !Keyboard.isComposing(e) then
      // The topmost layer in this window that takes it: one taking Escape only from inside passes it
      // on otherwise
      val active = Option(AnyRealm.activeElementOf(doc))
      layers
        .reverseIterator
        .find(l => (documentOf(l) eq doc) && (!l.escapeFromInside || active.exists(l.contains)))
        .foreach { layer =>
          e.preventDefault()
          ChangeCause.during(ChangeCause(ChangeReason.EscapeKey, ChangeSource.Keyboard))(
            layer.onDismiss()
          )
        }

  private def onPointerDown(doc: dom.Document, e: dom.Event): Unit =
    e.target match
      case AnyRealm.Node(target) =>
        // Walk a snapshot from the top: dismissing changes the stack
        val it    = layers.reverseIterator.toList.iterator
        var going = true
        while going && it.hasNext do
          val layer = it.next()
          if layer.contains(target) then
            going = false
          else if !layer.modal || (documentOf(layer) eq doc) then
            if layer.dismissOnOutside then
              ChangeCause.during(ChangeCause(ChangeReason.OutsidePress, ChangeSource.Pointer))(
                layer.onDismiss()
              )
            if layer.modal then
              going = false
      case _ =>

  private def install(doc: dom.Document): Cancelable =
    val key: js.Function1[dom.KeyboardEvent, Unit] = e => onKeyDown(doc, e)
    val press: js.Function1[dom.Event, Unit]       = e => onPointerDown(doc, e)
    doc.addEventListener("keydown", key)
    // Capture, so an app's stopPropagation inside the page doesn't hide the press
    doc.addEventListener("pointerdown", press, useCapture = true)
    Cancelable { () =>
      doc.removeEventListener("keydown", key)
      doc.removeEventListener("pointerdown", press, useCapture = true)
    }

end Dismiss
