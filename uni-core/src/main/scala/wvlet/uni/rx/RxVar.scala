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

import scala.collection.mutable.ArrayBuffer
import scala.language.higherKinds
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/**
  * A reactive variable supporting update and propagation of the updated value to the chained
  * operators
  */
class RxVar[A](private var currentValue: A) extends Rx[A] with RxVarOps[A]:
  override def toString: String                        = s"RxVar(${currentValue})"
  override def parents: Seq[Rx[?]]                     = Seq.empty
  private val subscribers: ArrayBuffer[RxEvent => Any] = ArrayBuffer.empty

  override def toOption[X, A1 >: A](implicit ev: A1 <:< Option[X]): RxOptionVar[X] =
    new RxOptionVar(this.asInstanceOf[RxVar[Option[X]]])

  override def get: A = currentValue

  override def foreach[U](f: A => U): Cancelable =
    val s =
      (ev: RxEvent) =>
        ev match
          case OnNext(v) =>
            f(v.asInstanceOf[A])
          case OnError(e) =>
            RxRunner.reportUnhandled(e)
          case OnFailure(e) =>
            RxRunner.reportUnhandled(e)
          case _ =>
    foreachEvent(s)

  /**
    * The event that ended this variable, replayed to a subscriber that attaches afterwards, or
    * null. Read under the lock, so a subclass sets it in the same locked step that propagates it.
    */
  protected def terminalEvent: RxEvent = null

  override def foreachEvent[U](effect: RxEvent => U): Cancelable =
    // Register the subscriber and send it the current state in one locked step, as propagateEvent
    // sends under the same lock: an update in between would otherwise reach it twice
    synchronized {
      subscribers += effect
      effect(OnNext(currentValue))
      val t = terminalEvent
      if t != null then
        effect(t)
    }
    Cancelable { () =>
      // #3109 Avoid concurrent modification of the subscriber list
      synchronized {
        // Unsubscribe if cancelled
        subscribers -= effect
      }
    }

  /**
    * Updates the variable and trigger the recalculation of the subscribers currentValue =>
    * newValue. This method will tigger the update only when the value changes. When the force flag
    * is true (default: false), it will always propagate the event to the downstream subscribers.
    *
    * Updates from several threads are applied one at a time: the updater and the subscribers run
    * while holding the lock of this variable, so keep the updater short and don't wait for another
    * thread in it.
    */
  override def update(updater: A => A, force: Boolean = false): Unit =
    // Read, write, and propagate in one locked step. Otherwise two threads can compute from the same
    // value and lose one update, or deliver their values in the opposite order of the writes
    synchronized {
      val newValue = updater(currentValue)
      if force || currentValue != newValue then
        currentValue = newValue
        propagateEvent(OnNext(newValue))
    }

  /**
    * Stop updating this variable and send an `OnCompletion` event to the downstream subscribers.
    * After this method is called, the behavior of the downstream subscribers is undefined for
    * further updates of this variable.
    */
  override def stop(): Unit = propagateEvent(OnCompletion)

  private def propagateEvent(e: RxEvent): Unit =
    // Wrap with a synchrnoized block to avoid concurrent modification of subscribers
    synchronized {
      // Iterate over a snapshot as a subscriber may unsubscribe while handling the event,
      // e.g., take(n) cancels its subscription right after the nth value
      val currentSubscribers = subscribers.toList
      currentSubscribers.foreach { s =>
        // The subscriber instance might be null if it is cleaned up in JS
        Option(s).foreach { subscriber =>
          try
            subscriber(e)
          catch
            case NonFatal(e) =>
              // A subscriber's handler threw: report it to that subscriber as an error. If it throws
              // again, log it, so the other subscribers still receive the event
              try
                subscriber(OnError(e))
              catch
                case NonFatal(e2) =>
                  RxRunner.reportUnhandled(e2)
        }
      }
    }

  /**
    * End this variable with a failure: subscribers receive `OnFailure(e)`.
    */
  override def setException(e: Throwable): Unit = propagateEvent(OnFailure(e))

end RxVar

object RxVar {}

/**
  * The variable behind `Rx.future` and `Rx.fromFuture`: None until the future completes, then its
  * value and OnCompletion, or OnFailure. A subscriber that attaches after the future completed
  * still receives that terminal event, so a future that fails before anyone subscribes is not lost.
  */
private[rx] class FutureVar[A] extends RxVar[Option[A]](None):
  // Guarded by this
  private var terminal: RxEvent = null

  override protected def terminalEvent: RxEvent = terminal

  def complete(result: Try[A]): Unit = synchronized {
    result match
      case Success(x) =>
        set(Some(x))
        terminal = OnCompletion
        stop()
      case Failure(e) =>
        terminal = OnFailure(e)
        setException(e)
  }

trait RxVarOps[A]:
  def get: A
  def foreach[U](f: A => U): Cancelable
  def :=(newValue: A): Unit  = set(newValue)
  def set(newValue: A): Unit = update { (x: A) =>
    newValue
  }

  def forceSet(newValue: A): Unit = update(
    { (x: A) =>
      newValue
    },
    force = true
  )

  /**
    * Update the variable and force notification to subscribers
    * @param updater
    */
  def forceUpdate(updater: A => A): Unit = update(updater, force = true)

  /**
    * Updates the variable and trigger the recalculation of the subscribers currentValue => newValue
    */
  def update(updater: A => A, force: Boolean = false): Unit

  /**
    * Propagate an error to the subscribers
    */
  def setException(e: Throwable): Unit

  def foreachEvent[U](effect: RxEvent => U): Cancelable

  /**
    * Stop updating this variable and send an `OnCompletion` event to the downstream subscribers.
    * After this method is called, the behavior of the downstream subscribers is undefined for
    * further updates of this variable.
    */
  def stop(): Unit

end RxVarOps
