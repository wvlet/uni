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
package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.rx.{Cancelable, Rx, RxVar}

import scala.scalajs.js

/**
  * Pointer drag tracking for a handle element: a splitter, a slider thumb, or a draggable card.
  *
  * Pressing the primary button on the handle starts a drag. The handle captures the pointer, so a
  * release outside the browser window still ends the drag. Moves are tracked on `window`, so the
  * drag continues when the pointer leaves a thin handle, and it ends on `pointerup` or
  * `pointercancel`. `onMove` receives the distance `(dx, dy)` from the start point, in CSS pixels.
  *
  * {{{
  *   val drag = PointerDrag(onMove = (dx, _) => offset := startOffset + dx)
  *   div(cls -> "handle", drag.bind)
  *   drag.dragging // Rx[Boolean], e.g. to turn off transitions while dragging
  * }}}
  *
  * With `onCancel`, Escape ends a drag as a cancel, and so does `pointercancel` (the browser took
  * the gesture over). `onCancel` runs instead of `onEnd`, while [[dragging]] is still true, and
  * should put back what the drag changed. The Escape key event is consumed, so it does not also
  * close an enclosing dialog, and the click that follows the release is swallowed.
  *
  * @param onMove
  *   called on every pointer move during a drag
  * @param onStart
  *   called when a drag starts, with the `pointerdown` event
  * @param onEnd
  *   called when a drag ends by release, or by anything but Escape when there is no `onCancel`
  * @param cursor
  *   a CSS cursor (e.g. "col-resize") shown on the whole page while dragging, so it does not
  *   flicker as the pointer leaves the handle. The previous cursor is restored when the drag ends.
  *   Empty keeps the page cursor.
  * @param canStart
  *   whether a `pointerdown` may start a drag, such as only one on a grip inside the element. A
  *   refused press keeps its default action (focus, text selection).
  * @param onCancel
  *   called when Escape, `pointercancel`, or a context menu (see `hold`) cancels a drag, with that
  *   `keydown`, `pointercancel`, or `contextmenu` event. Without it, Escape is ignored
  * @param hold
  *   which presses start a drag only after staying in place for [[PointerDrag.holdMillis]], such as
  *   touches on an element that also scrolls: a swipe then scrolls, and a long press drags. The
  *   element needs no `touch-action` for them. An app's own context menu that opens on the long
  *   press ends the drag as a cancel
  */
class PointerDrag(
    onMove: (Double, Double) => Unit,
    onStart: dom.PointerEvent => Unit = _ => (),
    onEnd: () => Unit = () => (),
    cursor: String = "",
    canStart: dom.PointerEvent => Boolean = _ => true,
    onCancel: Option[dom.Event => Unit] = None,
    hold: Option[dom.PointerEvent => Boolean] = None
):
  private val draggingVar: RxVar[Boolean] = Rx.variable(false)

  /** True while a drag is in progress. */
  def dragging: Rx[Boolean] = draggingVar

  /** Whether a drag is in progress, read synchronously. */
  def isDragging: Boolean = draggingVar.get

  private var stopWaiting: () => Unit = () => ()
  // Whether the current touch became a drag by holding
  private var heldTouch: Boolean = false

  private def press(e: dom.PointerEvent): Unit =
    // Only the primary button (left mouse button, touch, or pen contact) drags
    if e.button == 0 && !draggingVar.get && canStart(e) then
      val handle = e.currentTarget
      // The handle's own window, such as one a Dock panel was detached into
      val win =
        handle match
          case AnyRealm.Node(n) =>
            AnyRealm.windowOf(n)
          case _ =>
            dom.window
      heldTouch = false
      if hold.exists(_(e)) then
        // Not a second finger, whose press ended the first one's wait
        if e.isPrimary then
          stopWaiting()
          stopWaiting =
            PointerDrag.afterHold(win, e) { () =>
              heldTouch = true
              start(e, handle, win, held = true)
            }
      else
        // Keep the browser from selecting text or starting a native drag
        e.preventDefault()
        start(e, handle, win, held = false)

  private def start(
      e: dom.PointerEvent,
      handle: dom.EventTarget,
      win: dom.Window,
      held: Boolean
  ): Unit =
    val startX = e.clientX
    val startY = e.clientY
    // Follow only the pointer that started the drag, so a second finger does not move it
    val pointerId  = e.pointerId
    val body       = win.document.body
    val prevCursor = body.style.cursor
    draggingVar := true
    if cursor.nonEmpty then
      body.style.cursor = cursor
    PointerDrag.capture(handle, pointerId)
    onStart(e)
    lazy val move: js.Function1[dom.PointerEvent, Unit] =
      (ev: dom.PointerEvent) =>
        if ev.pointerId == pointerId then
          onMove(ev.clientX - startX, ev.clientY - startY)
    def finish(callback: () => Unit, releaseCapture: Boolean = true): Unit =
      win.removeEventListener("pointermove", move)
      win.removeEventListener("pointerup", end)
      win.removeEventListener("pointercancel", end)
      win.removeEventListener("keydown", escape, useCapture = true)
      win.removeEventListener("contextmenu", menu)
      // Before `dragging` turns false, so a cancel's writes still belong to this drag
      callback()
      if releaseCapture then
        PointerDrag.release(handle, pointerId)
      if cursor.nonEmpty then
        body.style.cursor = prevCursor
      draggingVar := false
    // Anything but a release cancels
    def stop(ev: dom.Event): Unit =
      onCancel match
        case Some(cancel) if ev.`type` != "pointerup" =>
          finish(() => cancel(ev))
        case _ =>
          finish(() => ())
          onEnd()
    lazy val end: js.Function1[dom.PointerEvent, Unit] =
      (ev: dom.PointerEvent) =>
        if ev.pointerId == pointerId then
          stop(ev)
    lazy val escape: js.Function1[dom.KeyboardEvent, Unit] =
      (ev: dom.KeyboardEvent) =>
        onCancel.foreach { cancel =>
          if ev.key == "Escape" && !Keyboard.isComposing(ev) then
            // Not also an overlay's dismiss or a list's clear-selection
            ev.preventDefault()
            ev.stopPropagation()
            // Keep the capture, so the release is seen even outside the window; it ends with it
            finish(() => cancel(ev), releaseCapture = false)
            PointerDrag.swallowClickAfterRelease(win, pointerId)
        }
    // A long press also asks for a menu: an app's own one opens instead of the drag, and the
    // browser's would take the touch over
    lazy val menu: js.Function1[dom.Event, Unit] =
      (ev: dom.Event) =>
        if ev.defaultPrevented then
          stop(ev)
        else
          ev.preventDefault()
    if held then
      win.addEventListener("contextmenu", menu)
    win.addEventListener("pointermove", move)
    win.addEventListener("pointerup", end)
    win.addEventListener("pointercancel", end)
    if onCancel.isDefined then
      // Capture, so the drag sees Escape before any element or overlay does
      win.addEventListener("keydown", escape, useCapture = true)

  end start

  /**
    * The modifier to put on the handle element. Add `touch-action: none` to the handle (e.g.
    * Tailwind's `touch-none`) so touch drags are not taken over by scrolling, except for touches
    * that `hold`.
    */
  def bind: DomNode =
    val down = EventListenerBinding(
      "pointerdown",
      {
        case AnyRealm.PointerEvent(e) =>
          press(e)
        case _ =>
      }
    )
    if hold.isEmpty then
      down
    else
      DomNode.group(down, OnMount(keepTouch))

  // A held touch neither scrolls nor, when it ends, clicks
  private val onTouch: js.Function1[dom.Event, Unit] =
    e =>
      if heldTouch && e.cancelable then
        e.preventDefault()

  // The browser asks only listeners that were there when the touch started. These stay when the
  // element unmounts, as a list that scrolls during a drag may drop the dragged item.
  private def keepTouch(el: dom.HTMLElement): Cancelable =
    Seq("touchmove", "touchend").foreach(
      el.addEventListener(
        _,
        onTouch,
        new dom.EventListenerOptions:
          passive = false
      )
    )
    Cancelable(() => stopWaiting())

end PointerDrag

object PointerDrag:
  /** How long a press stays in place before it starts a drag that waits for a `hold`. */
  val holdMillis: Double = 400

  // How far, in CSS pixels, a finger may drift while it holds
  private val holdSlop: Double = 10

  // Runs `begin` once the press `e` has stayed in place. Returns what ends the wait
  private def afterHold(win: dom.Window, e: dom.PointerEvent)(begin: () => Unit): () => Unit =
    var timer                                           = 0
    lazy val move: js.Function1[dom.PointerEvent, Unit] =
      ev =>
        if ev.pointerId == e.pointerId &&
          math.hypot(ev.clientX - e.clientX, ev.clientY - e.clientY) > holdSlop
        then
          stop()
    // Any release or further press, such as the second finger of a pinch
    lazy val other: js.Function1[dom.PointerEvent, Unit] = _ => stop()
    // The browser may see the long press first. An app's own menu then opens instead of the drag.
    lazy val menu: js.Function1[dom.Event, Unit] =
      ev =>
        stop()
        if !ev.defaultPrevented then
          ev.preventDefault()
          begin()
    def stop(): Unit =
      win.clearTimeout(timer)
      win.removeEventListener("contextmenu", menu)
      win.removeEventListener("pointermove", move, useCapture = true)
      Seq("pointerup", "pointercancel", "pointerdown").foreach(
        win.removeEventListener(_, other, useCapture = true)
      )
    win.addEventListener("contextmenu", menu)
    win.addEventListener("pointermove", move, useCapture = true)
    Seq("pointerup", "pointercancel", "pointerdown").foreach(
      win.addEventListener(_, other, useCapture = true)
    )
    timer = win.setTimeout(
      () =>
        stop()
        begin()
      ,
      holdMillis
    )
    () => stop()

  end afterHold

  private def capture(target: dom.EventTarget, pointerId: Double): Unit = callCapture(
    target,
    "setPointerCapture",
    pointerId
  )

  private def release(target: dom.EventTarget, pointerId: Double): Unit = callCapture(
    target,
    "releasePointerCapture",
    pointerId
  )

  // Best effort: a synthetic event's pointer is not active, and some environments lack capture
  private def callCapture(target: dom.EventTarget, method: String, pointerId: Double): Unit =
    target match
      case AnyRealm.Element(el) =>
        val d = el.asInstanceOf[js.Dynamic]
        if js.typeOf(d.selectDynamic(method)) == "function" then
          try
            d.applyDynamic(method)(pointerId)
          catch
            case _: js.JavaScriptException =>
      case _ =>

  // After an Escape cancel the button is still down; its release must not click the handle
  private def swallowClickAfterRelease(win: dom.Window, pointerId: Double): Unit =
    lazy val click: js.Function1[dom.Event, Unit] =
      e =>
        e.preventDefault()
        e.stopImmediatePropagation()
    def stop(): Unit =
      win.removeEventListener("click", click, useCapture = true)
      win.removeEventListener("pointerup", up, useCapture = true)
      win.removeEventListener("pointercancel", up, useCapture = true)
      win.removeEventListener("pointerdown", press, useCapture = true)
    lazy val up: js.Function1[dom.PointerEvent, Unit] =
      ev =>
        if ev.pointerId == pointerId then
          // The click follows the pointerup in the same task
          win.setTimeout(() => stop(), 0)
    // A missed release (no capture, outside the window) must not swallow the next press's click
    lazy val press: js.Function1[dom.Event, Unit] = _ => stop()
    win.addEventListener("click", click, useCapture = true)
    win.addEventListener("pointerup", up, useCapture = true)
    win.addEventListener("pointercancel", up, useCapture = true)
    win.addEventListener("pointerdown", press, useCapture = true)

end PointerDrag

/**
  * Allowed sizes of a resizable element, in CSS pixels.
  *
  * @param default
  *   the initial size, restored by double-clicking a [[PaneResize]] handle
  */
case class SizeRange(min: Int, default: Int, max: Int):
  require(min <= default && default <= max, s"Expected min <= default <= max: ${this}")

  /** The nearest size within this range. */
  def clamp(size: Int): Int = math.max(min, math.min(max, size))

/**
  * The direction a [[PaneResize]] handle moves to make its pane larger. A handle on a sidebar's
  * right edge grows the pane as it moves `Right`; a handle on the left edge of a right-hand dock
  * grows it as it moves `Left`.
  */
enum ResizeDirection:
  case Right,
    Left,
    Down,
    Up

  def isHorizontal: Boolean = this == Right || this == Left

/**
  * Drag-to-resize binding for a pane handle: dragging changes `size` within `range`, and
  * double-clicking restores `range.default`. Only the behaviour is provided; the handle's look and
  * placement are up to the app.
  *
  * {{{
  *   val width  = Rx.variable(272)
  *   val resize = PaneResize(width, SizeRange(min = 208, default = 272, max = 480), ResizeDirection.Right)
  *   aside(
  *     styleAttr -> width.map(w => s"width: \${w}px"),
  *     div(cls -> "absolute right-0 inset-y-0 w-2 cursor-col-resize touch-none",
  *       ariaLabel -> "Resize sidebar", resize.bind),
  *     content
  *   )
  * }}}
  *
  * The handle gets `role="separator"` and `aria-orientation`; give it an `aria-label` too.
  *
  * Escape during a drag, or a `pointercancel`, puts back the size from before the drag.
  *
  * `size` is kept within `range`: construction clamps a stale value restored from storage (e.g.
  * saved under a larger max) before the pane renders, and while the handle is mounted, a value
  * written from outside a drag (e.g. by another tab through a storage event) is clamped too.
  *
  * @param size
  *   the pane's width (horizontal) or height (vertical) in CSS pixels
  * @param grow
  *   the direction a drag makes the pane larger
  * @param onDoubleClick
  *   what a double-click on the handle does instead of [[reset]], e.g. a wrapper that reports the
  *   reset differently from a drag
  * @param onCancel
  *   what a cancelled drag does instead of writing the start size back to `size`. It receives the
  *   start size and the Escape `keydown` or `pointercancel` event
  * @param onClamp
  *   what a clamp while mounted does instead of writing the clamped size to `size`
  */
class PaneResize(
    size: RxVar[Int],
    range: SizeRange,
    grow: ResizeDirection,
    onDoubleClick: Option[() => Unit] = None,
    onCancel: Option[(Int, dom.Event) => Unit] = None,
    onClamp: Option[Int => Unit] = None
):
  private var startSize = 0

  // A restored size may predate the current range; write only when it is out of range
  private val clamped = range.clamp(size.get)
  if clamped != size.get then
    size := clamped

  private val drag = PointerDrag(
    onStart = _ => startSize = size.get,
    onMove =
      (dx, dy) =>
        val delta =
          grow match
            case ResizeDirection.Right =>
              dx
            case ResizeDirection.Left =>
              -dx
            case ResizeDirection.Down =>
              dy
            case ResizeDirection.Up =>
              -dy
        size := range.clamp((startSize + delta).round.toInt)
    ,
    cursor =
      if grow.isHorizontal then
        "col-resize"
      else
        "row-resize"
    ,
    onCancel = Some(e => onCancel.fold(size := startSize)(_(startSize, e)))
  )

  // A value written later from outside a drag; a refused write is not retried
  private def keepInRange(): Cancelable =
    var mounted       = true
    def clamp(): Unit =
      val v       = size.get
      val clamped = range.clamp(v)
      if mounted && clamped != v then
        onClamp.fold(size := clamped)(_(clamped))
    val watching = size.foreach { v =>
      if range.clamp(v) != v then
        // In a microtask, so every subscriber sees the written value before the clamped one, and
        // none is left holding the out-of-range value; nothing paints in between
        js.Promise.resolve[Unit](()).`then`[Unit](_ => clamp())
    }
    Cancelable { () =>
      mounted = false
      watching.cancel
    }

  /** True while the handle is being dragged, e.g. to turn off a width transition. */
  def dragging: Rx[Boolean] = drag.dragging

  /** Restore the default size. */
  def reset(): Unit = size := range.default

  private def doubleClick(): Unit = onDoubleClick.fold(reset())(_())

  /** The modifier to put on the handle element. */
  def bind: DomNode = DomNode.group(
    HtmlTags.attr("role")("separator"),
    // The separator line runs across the drag direction
    HtmlTags.attr("aria-orientation")(
      if grow.isHorizontal then
        "vertical"
      else
        "horizontal"
    ),
    drag.bind,
    EventListenerBinding("dblclick", _ => doubleClick()),
    OnMount(_ => keepInRange())
  )

end PaneResize
