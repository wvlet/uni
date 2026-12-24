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
import wvlet.uni.dom.AnyRealm

import scala.collection.mutable.ArrayBuffer
import scala.scalajs.js

/**
  * The undo history of a [[CodeEditor]]. Chromium ends a typing run at any change to the page, and
  * the editor redraws its colored line on every key, so native undo would take back one character
  * at a time. This history groups typing by word, keeps each helper edit as one step, and puts the
  * selection back on undo and redo.
  *
  * @param listen
  *   adds an event listener that the editor removes on unmount
  * @param previous
  *   the steps from before the editor was mounted again, continued when the text is still the same
  */
private[ui] class EditHistory(
    input: dom.html.TextArea,
    listen: (dom.EventTarget, String) => (dom.Event => Unit) => Unit,
    previous: Option[EditHistory.Saved] = None
):
  import EditHistory.*

  // The window the editor is in, which may be a detached Dock window
  private val page = AnyRealm.documentOf(input)
  private val win  = AnyRealm.windowOf(input)

  private def focused: Boolean = page.activeElement eq input

  private val undoSteps = ArrayBuffer.empty[Step]
  private val redoSteps = ArrayBuffer.empty[Step]
  // The text this history last saw
  private var last = input.value
  // The selection before the input the browser is about to apply
  private var selBefore = (0, 0)
  // Inside a user edit (from beforeinput to input), a helper edit, or an undo or redo
  private var userEdit = false
  private var helper   = false
  private var applying = false
  // An IME composition: the text and selection when it started, and its step so far
  private var composeBase: String       = null
  private var composeSel                = (0, 0)
  private var composeStep: Option[Step] = None
  private var lastKind: String          = ""
  // Counts composition starts and ends, so a late end of one composition leaves the next alone
  private var composeCount = 0
  // A text change not yet matched by an input event
  private var pendingWrite: String = null
  // Steps from before a remount, which the browser knows nothing of until `offerMenu`
  private var menuPending = false
  // The browser's last step in the text area is one of `offerMenu`
  private var offered = false

  previous
    .filter(_.text == last)
    .foreach { p =>
      undoSteps ++= p.undoSteps
      redoSteps ++= p.redoSteps
      menuPending = true
    }

  /** The steps, for the history of the text area that the editor gets when it is mounted again */
  def saved: Saved = Saved(last, undoSteps.toSeq, redoSteps.toSeq)

  listen(input, "beforeinput") { e =>
    inputTypeOf(e) match
      // From the Edit or context menu; keys are handled at keydown. Chromium sends these to the text
      // area even while another field (as the find bar's) has focus: leave those to that field.
      case "historyUndo" if focused =>
        e.preventDefault()
        undo()
      case "historyRedo" if focused =>
        e.preventDefault()
        redo()
      case "historyUndo" | "historyRedo" =>
        // Undoing an offered step would move the focus here
        if offered then
          e.preventDefault()
      case _ =>
        userEdit = true
        selBefore = (input.selectionStart, input.selectionEnd)
  }

  listen(input, "compositionstart") { _ =>
    composeCount += 1
    composeBase = input.value
    composeSel = (input.selectionStart, input.selectionEnd)
    composeStep = None
  }

  listen(input, "compositionend") { _ =>
    // Safari sends the composition's last input events after compositionend: end it after them
    composeCount += 1
    val count = composeCount
    win.setTimeout(
      () =>
        if count == composeCount then
          composeBase = null
          composeStep = None,
      0
    )
    // The next typing starts a new step
    lastKind = ""
  }

  listen(input, "input") { e =>
    pendingWrite = null
    offered = false
    try
      if !helper && !applying then
        val kind = inputTypeOf(e)
        if kind == "historyUndo" || kind == "historyRedo" then
          // Undone by the browser after all (as by execCommand): this history no longer matches
          clear()
        else if composeBase != null then
          composed()
        else
          typed(kind)
    finally userEdit = false
  }

  /**
    * The editor's text became `value`. Outside an edit of the text area, the app set it: start a
    * new history, as Monaco's setValue does. An edit without beforeinput (an editing command) can
    * reach here before this history's input listener, so that case waits for the event to finish.
    */
  def textChanged(value: String): Unit =
    if !userEdit && !helper && !applying then
      if pendingWrite == null then
        win.setTimeout(
          () =>
            val v = pendingWrite
            pendingWrite = null
            if v != null && v != last then
              clear()
              last = v
          ,
          0
        )
      pendingWrite = value

  /** Run a helper edit as one undo step that puts back `selection` on undo */
  def helperEdit(selection: (Int, Int))(edit: => (Int, Int)): Unit =
    val before = last
    helper = true
    val selAfter =
      try edit
      finally helper = false
    push(diff(before, input.value, selection, selAfter))
    lastKind = ""

  /**
    * Replace `[start, end)` with `text` as one helper step, then select `selection`. Undo puts back
    * the selection from before.
    */
  def replace(start: Int, end: Int, text: String, selection: (Int, Int)): Unit =
    helperEdit((input.selectionStart, input.selectionEnd)) {
      edit(start, end, text)
      input.setSelectionRange(selection._1, selection._2)
      selection
    }

  /** Mod-Z undoes, and Shift-Mod-Z (or Ctrl-Y outside macOS) redoes; false for other keys */
  def key(e: dom.KeyboardEvent, mac: Boolean): Boolean =
    val p = KeyPress(e.key, e.code, e.metaKey, e.ctrlKey, e.shiftKey, e.altKey)
    if undoKey.matches(p, mac) then
      undo()
      true
    else if redoKey.matches(p, mac) || (!mac && ctrlYKey.matches(p, false)) then
      redo()
      true
    else
      false

  def undo(): Unit =
    undoStep()
    offerRedo()

  def redo(): Unit =
    redoStep()
    offerRedo()

  private def undoStep(): Unit = undoSteps
    .lastOption
    .foreach { s =>
      undoSteps.remove(undoSteps.size - 1)
      lastKind = ""
      if apply(s.start, s.start + s.inserted.length, s.removed) then
        redoSteps += s
        input.setSelectionRange(s.selBefore._1, s.selBefore._2)
        if s.withPrevious then
          undoStep()
    }

  private def redoStep(): Unit = redoSteps
    .lastOption
    .foreach { s =>
      redoSteps.remove(redoSteps.size - 1)
      lastKind = ""
      if apply(s.start, s.start + s.removed.length, s.inserted) then
        undoSteps += s
        input.setSelectionRange(s.selAfter._1, s.selAfter._2)
        if redoSteps.lastOption.exists(_.withPrevious) then
          redoStep()
    }

  /**
    * Enable the browser's Redo menu item while there is a step to redo. An undo here is an edit to
    * the browser, which clears its redo steps, so give it one: type a character and have the
    * browser undo it, unseen by the app. The menu item then sends `historyRedo` to this history.
    */
  private def offerRedo(): Unit =
    if redoSteps.nonEmpty && focused && input.value.length <= maxOffer then
      unseen {
        if page.execCommand("insertText", false, " ") then
          page.execCommand("undo")
      }

  /**
    * Enable the browser's Undo and Redo menu items for the steps from before a remount, at the
    * first focus after it. An item that is enabled already belongs to another field's steps, which
    * an offered step would drop or cover.
    */
  def offerMenu(): Unit =
    if menuPending && focused && !input.readOnly then
      menuPending = false
      val canUndo = page.queryCommandEnabled("undo")
      val canRedo = page.queryCommandEnabled("redo")
      if undoSteps.nonEmpty && !canUndo && !canRedo && input.value.length <= maxOffer then
        unseen(editNothing())
        offered = true
      if redoSteps.nonEmpty && !canRedo then
        offerRedo()
        offered = true

  /** The editor set the text area's text, which drops the browser's own steps */
  def menuLost(): Unit = menuPending = undoSteps.nonEmpty || redoSteps.nonEmpty

  /** One step for the browser that changes nothing: replace a character with itself */
  private def editNothing(): Unit =
    val i = input.value.indexWhere(c => c >= ' ' && c <= '~')
    if i >= 0 then
      input.setSelectionRange(i, i + 1)
      page.execCommand("insertText", false, input.value.substring(i, i + 1))
    else
      input.setSelectionRange(0, 0)
      if page.execCommand("insertText", false, " ") then
        page.execCommand("delete")

  /**
    * Run editing commands that leave the text as it is, without the app or the editor seeing them
    */
  private def unseen(commands: => Unit): Unit =
    val value                               = input.value
    val selection                           = (input.selectionStart, input.selectionEnd)
    val hide: js.Function1[dom.Event, Unit] = _.stopImmediatePropagation()
    val events                              = Seq("beforeinput", "input")
    events.foreach(win.addEventListener(_, hide, true))
    try commands
    finally events.foreach(win.removeEventListener(_, hide, true))
    if input.value != value then
      input.value = value
    input.setSelectionRange(selection._1, selection._2)

  private def clear(): Unit =
    undoSteps.clear()
    redoSteps.clear()
    composeStep = None
    lastKind = ""
    last = input.value

  /** Replace `[start, end)` with `text`, and tell the editor and the app; false when refused */
  private def apply(start: Int, end: Int, text: String): Boolean =
    if end > input.value.length then
      clear()
      false
    else
      val expected = input.value.substring(0, start) + text + input.value.substring(end)
      applying = true
      try edit(start, end, text)
      finally applying = false
      if input.value == expected then
        last = expected
        true
      else
        // The app's onChange refused the change
        clear()
        false

  /**
    * Replace `[start, end)` with `text` through the browser's editing command, which keeps its Undo
    * menu item enabled, or else set the range and send an input event
    */
  private def edit(start: Int, end: Int, text: String): Unit =
    input.setSelectionRange(start, end)
    val done =
      focused && (
        if text.isEmpty then
          start == end || page.execCommand("delete")
        else
          page.execCommand("insertText", false, text)
      )
    if !done then
      input.asInstanceOf[js.Dynamic].setRangeText(text, start, end)
      input.dispatchEvent(
        dom.Event(
          "input",
          new dom.EventInit:
            bubbles = true
        )
      )

  private def typed(kind: String): Unit =
    val selAfter = (input.selectionStart, input.selectionEnd)
    val sel      =
      if userEdit then
        selBefore
      else
        selAfter
    val step = diff(last, input.value, sel, selAfter)
    // No change, as when the app's onChange refused the edit
    if step.removed.isEmpty && step.inserted.isEmpty then
      return
    val now    = js.Date.now()
    val merged = undoSteps
      .lastOption
      .filter(p => kind == lastKind && now - p.time < groupMillis && kind.nonEmpty)
      .exists(p => mergeTyping(p, step, kind, now))
    if !merged then
      // A drag moves text with a delete and then an insert: undo them together
      step.withPrevious = kind == "insertFromDrop" && lastKind == "deleteByDrag"
      push(step)
    lastKind = kind

  /** Merge a typed edit into the previous step of the same kind; false when it starts a new one */
  private def mergeTyping(p: Step, s: Step, kind: String, now: Double): Boolean =
    val ok =
      kind match
        case "insertText" =>
          // A word ends at the space after it; spaces alone join the next word
          s.removed.isEmpty && s.start == p.start + p.inserted.length && !(
            p.inserted.exists(!_.isWhitespace) && p.inserted.last.isWhitespace &&
              s.inserted.exists(!_.isWhitespace)
          )
        case "deleteContentBackward" =>
          s.inserted.isEmpty && p.inserted.isEmpty && s.start + s.removed.length == p.start
        case "deleteContentForward" =>
          s.inserted.isEmpty && p.inserted.isEmpty && s.start == p.start
        case _ =>
          false
    if ok then
      kind match
        case "insertText" =>
          p.inserted += s.inserted
        case "deleteContentBackward" =>
          p.start = s.start
          p.removed = s.removed + p.removed
        case _ =>
          p.removed += s.removed
      p.selAfter = s.selAfter
      p.time = now
      last = input.value
      redoSteps.clear()
    ok

  /** One step from the text before the composition to the text now */
  private def composed(): Unit =
    composeStep.foreach(s => undoSteps -= s)
    val step = diff(
      composeBase,
      input.value,
      composeSel,
      (input.selectionStart, input.selectionEnd)
    )
    composeStep = Some(step)
    push(step)

  private def push(step: Step): Unit =
    if step.removed.nonEmpty || step.inserted.nonEmpty then
      undoSteps += step
      var size = undoSteps.iterator.map(s => s.removed.length + s.inserted.length).sum
      while undoSteps.size > maxSteps || (size > maxChars && undoSteps.size > 1) do
        size -= undoSteps.head.removed.length + undoSteps.head.inserted.length
        undoSteps.remove(0)
      redoSteps.clear()
    last = input.value

end EditHistory

private[ui] object EditHistory:
  private val undoKey  = KeyStroke("z", mod = true)
  private val redoKey  = KeyStroke("z", mod = true, shift = true)
  private val ctrlYKey = KeyStroke("y", ctrl = true)
  private val maxSteps = 1000
  // Characters kept in all steps together
  private val maxChars    = 10_000_000
  private val groupMillis = 1000.0
  // In a longer text, two more editing commands would slow down undo
  private val maxOffer = 500_000

  /** The steps of a history and the text they apply to */
  class Saved(
      private[EditHistory] val text: String,
      private[EditHistory] val undoSteps: Seq[Step],
      private[EditHistory] val redoSteps: Seq[Step]
  )

  private[EditHistory] class Step(
      var start: Int,
      var removed: String,
      var inserted: String,
      val selBefore: (Int, Int),
      var selAfter: (Int, Int),
      var time: Double
  ):
    // Undone and redone together with the step before it
    var withPrevious = false
  end Step

  /** The changed range between two texts, by their common prefix and suffix */
  private def diff(a: String, b: String, selBefore: (Int, Int), selAfter: (Int, Int)): Step =
    var p = 0
    val n = math.min(a.length, b.length)
    while p < n && a.charAt(p) == b.charAt(p) do
      p += 1
    var s = 0
    while s < n - p && a.charAt(a.length - 1 - s) == b.charAt(b.length - 1 - s) do
      s += 1
    Step(
      p,
      a.substring(p, a.length - s),
      b.substring(p, b.length - s),
      selBefore,
      selAfter,
      js.Date.now()
    )

  private def inputTypeOf(e: dom.Event): String =
    val t = e.asInstanceOf[js.Dynamic].inputType
    if js.isUndefined(t) || t == null then
      ""
    else
      t.toString

end EditHistory
