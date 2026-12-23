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
package wvlet.uni.rx

import scala.collection.mutable
import scala.util.control.NonFatal

/**
  * Holds the sources of a run back while its downstream is full. A source that finds the valve
  * closed leaves its continuation here and returns. The continuations go on first come, first
  * served.
  *
  * Operators put valves in front of the streams they subscribe to, so valves form a path from a
  * source down to the sink. A source passes only if all of them are open. A valve is busy while a
  * source above it is paused at a valve further down, or goes on from there: a blocked thread would
  * still be inside the stream then.
  *
  * @param parent
  *   the next valve on the way to the sink, or null
  * @param offload
  *   runs a continuation. It may read a file or block, so it must not hold the thread that opened
  *   the valve
  */
private[uni] class RxValve(parent: RxValve, offload: (() => Unit) => Unit):
  def this(parent: RxValve = null) = this(
    parent,
    if parent == null then
      body => compat.runBlocking(body())
    else
      parent.offloading
  )

  private def offloading: (() => Unit) => Unit = offload

  /** `above` has the valves that the source passed before this one, the nearest to it first */
  private class Waiter(val resume: () => Unit, val above: List[RxValve])

  // The fields below are guarded by this. A lock of a valve further up may be taken under it
  private var closed             = false
  private val waiting            = mutable.Queue.empty[Waiter]
  private var working            = 0
  private var onIdle: () => Unit = null

  def close(): Unit = synchronized {
    closed = true
  }

  /** Let the sources read on. Call `resume` afterwards, outside any lock */
  def open(): Unit = synchronized {
    closed = false
  }

  /**
    * Leave a continuation if a valve on the way to the sink is closed. Returns false if the caller
    * can go on. The continuation must check again: a valve may be closed by the time it runs.
    */
  private[rx] def await(resume: () => Unit): Boolean = park(resume, Nil)

  private def park(resume: () => Unit, above: List[RxValve]): Boolean =
    val left = synchronized {
      if closed then
        above.foreach(_.enter())
        waiting.enqueue(Waiter(resume, above))
      closed
    }
    left || (parent != null && parent.park(resume, above :+ this))

  /**
    * Run the continuations until the valve is closed again. Does nothing while it is closed. The
    * sources that go on may be a part of a stream further down, so the valves there are busy until
    * they return.
    */
  def resume(): Unit =
    var next = take()
    while next != null do
      val w = next
      below.foreach(_.enter())
      offload { () =>
        report(w.resume())
        // The nearest first: its input may go on, as a part of the streams further down
        w.above.foreach(_.leave())
        below.foreach(_.leave())
      }
      next = take()

  private def take(): Waiter = synchronized {
    if closed || waiting.isEmpty then
      null
    else
      waiting.dequeue()
  }

  private val below: List[RxValve] =
    if parent == null then
      Nil
    else
      parent :: parent.below

  private[rx] def isBusy: Boolean = synchronized(working > 0)

  /** Call `f` once this valve is no longer busy. Returns false, without a call, if it isn't busy */
  private[rx] def whenIdle(f: () => Unit): Boolean = synchronized {
    if working > 0 then
      onIdle = f
    working > 0
  }

  private def enter(): Unit = synchronized {
    working += 1
  }

  private def leave(): Unit =
    val f = synchronized {
      working -= 1
      if working == 0 then
        val f = onIdle
        onIdle = null
        f
      else
        null
    }
    if f != null then
      report(f())

  // The source that started this work has returned long ago
  private def report(body: => Unit): Unit =
    try
      body
    catch
      case NonFatal(e) =>
        RxRunner.reportUnhandled(e)

end RxValve
