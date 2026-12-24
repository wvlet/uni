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
import wvlet.uni.dom.AnyRealm

/**
  * One pending timeout in the window an element is shown in. The page's own timers slow down to one
  * a second while a detached Dock window covers the page. Timer ids are per window, so this keeps
  * the window to cancel in.
  */
private[ui] class WindowTimer:
  private var pending: Option[(dom.Window, Int)] = None

  def isPending: Boolean = pending.nonEmpty

  /** Run `f` after `millis` in the window of `node`, instead of what was pending. */
  def start(node: dom.Node, millis: Double)(f: => Unit): Unit =
    cancel()
    val w  = AnyRealm.windowOf(node)
    val id = w.setTimeout(
      () =>
        pending = None
        f
      ,
      millis
    )
    pending = Some((w, id))

  def cancel(): Unit =
    pending.foreach((w, id) => w.clearTimeout(id))
    pending = None

end WindowTimer
