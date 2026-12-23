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
import scala.language.higherKinds
import scala.util.{Failure, Success, Try}

/**
  * A reactive variable supporting update and propagation of the updated value to the chained
  * operators
  */
class RxVar[A](initialValue: A) extends Rx[A] with RxVarOps[A] with RxState[A]:
  @volatile
  private var cell: RxState.Cell = RxState.Cell(initialValue)

  private def currentValue: A = cell.value.asInstanceOf[A]

  override def toString: String    = s"RxVar(${currentValue})"
  override def parents: Seq[Rx[?]] = Seq.empty

  // The lock guards the fields below and writes of `cell`. Subscribers are called outside it, as
  // they may reach into other variables. Not `this`, which a subclass may lock while it writes
  private def lock: AnyRef = node

  private var subscribers = Vector.empty[RxState.Subscriber]
  // The event that ended this variable, if it is replayed to a later subscriber
  @volatile
  private var replayedEnd: RxEvent = null

  // The thread that is delivering to the subscribers, or null
  private var owner: Thread = null
  // Deliveries that other threads left to the owner. Null until the first one
  private var waiting: mutable.Queue[RxState.Delivery] = null

  override def toOption[X, A1 >: A](implicit ev: A1 <:< Option[X]): RxOptionVar[X] =
    new RxOptionVar(this.asInstanceOf[RxVar[Option[X]]])

  override def get: A =
    RxState.checkRead(node)
    currentValue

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

  override def foreachEvent[U](effect: RxEvent => U): Cancelable =
    RxState.checkRead(node)
    val subscriber = RxState.Subscriber(effect)
    subscriber.starting = Thread.currentThread()
    // Register and read the state in one locked step, so an update or an end is either part of
    // that state or sent afterwards
    var end: RxEvent    = null
    val c: RxState.Cell = lock.synchronized {
      subscribers = subscribers :+ subscriber
      subscriber.lastCell = cell
      end = replayedEnd
      cell
    }
    // Send the state on this thread, even if another one owns the deliveries: callers expect it
    // when this returns
    try
      effect(c.event)
      if end != null then
        effect(end)
    finally
      started(subscriber)
    Cancelable(() => unsubscribe(subscriber))

  private def unsubscribe(s: RxState.Subscriber): Unit =
    // Mark it first, so a delivery in progress skips it
    s.cancelled = true
    lock.synchronized {
      subscribers = subscribers.filterNot(_ eq s)
    }

  // Let other threads deliver to the subscriber, and send what they skipped
  private def started(s: RxState.Subscriber): Unit =
    var d: RxState.Delivery = null
    lock.synchronized {
      s.starting = null
      if (s.lastCell ne cell) || s.missedEnd != null then
        d = RxState.Delivery(cell, s.missedEnd, Vector(s), catchUp = true)
        d.run = claim(d)
    }
    if d != null then
      try
        RxState.delivering(perform(d))
      catch
        case e: Throwable =>
          // The caller gets no Cancelable to unsubscribe with
          unsubscribe(s)
          throw e

  /**
    * Updates the variable and trigger the recalculation of the subscribers currentValue =>
    * newValue. This method will tigger the update only when the value changes. When the force flag
    * is true (default: false), it will always propagate the event to the downstream subscribers.
    */
  override def update(updater: A => A, force: Boolean = false): Unit =
    RxState.checkWrite()
    val newValue = updater(currentValue)
    if force || currentValue != newValue then
      publish(hasValue = true, newValue, force = force)

  /**
    * Stop updating this variable and send an `OnCompletion` event to the downstream subscribers.
    * After this method is called, the behavior of the downstream subscribers is undefined for
    * further updates of this variable.
    */
  override def stop(): Unit = end(OnCompletion)

  /** Throws when called in the function of `Rx.computed`, which must not write state */
  private[uni] def checkWrite(): Unit = RxState.checkWrite()

  private def end(e: RxEvent): Unit =
    RxState.checkWrite()
    publish(end = e)

  /**
    * Store a value, an end, or both in one locked step, and deliver them outside the lock
    *
    * @param replayEnd
    *   send the end also to subscribers that attach afterwards
    */
  private[rx] def publish(
      hasValue: Boolean = false,
      value: A = null.asInstanceOf[A],
      end: RxEvent = null,
      force: Boolean = false,
      replayEnd: Boolean = false
  ): Unit = deliver(enqueue(hasValue, value, end, force, replayEnd))

  /**
    * The locked step of `publish`. The caller must pass the result to `deliver`, since this thread
    * may own the deliveries from here on
    */
  private def enqueue(
      hasValue: Boolean,
      value: A,
      end: RxEvent,
      force: Boolean,
      replayEnd: Boolean
  ): RxState.Delivery =
    var d: RxState.Delivery = null
    lock.synchronized {
      var c: RxState.Cell = null
      if hasValue then
        c = cell.next(value, force)
        cell = c
        // In the same step, so the epoch has advanced before this write can be delivered
        node.written()
      if replayEnd then
        replayedEnd = end
      val computed = node.computedSubscribers
      if subscribers.nonEmpty || computed.nonEmpty then
        d = RxState.Delivery(c, end, subscribers, computed)
        d.run = claim(d)
    }
    d

  end enqueue

  // Call outside the lock
  private def deliver(d: RxState.Delivery): Unit =
    if d != null then
      RxState.delivering(perform(d))

  /**
    * Store a value as `update` does, for a subclass that writes under its own lock. The caller must
    * run the returned delivery once, after it has released that lock.
    */
  private[uni] def store(newValue: A, force: Boolean = false): () => Unit =
    RxState.checkWrite()
    if force || currentValue != newValue then
      val d = enqueue(hasValue = true, newValue, end = null, force = force, replayEnd = false)
      () => deliver(d)
    else
      () => ()

  /** Who runs a delivery. Call under the lock */
  private def claim(d: RxState.Delivery): Run =
    val me = Thread.currentThread()
    if owner eq me then
      Run.Nested
    else if d.targets.isEmpty then
      // Only computed values are affected. They serialize their own deliveries
      Run.Nested
    else if owner == null then
      owner = me
      Run.Outermost
    else
      if waiting == null then
        waiting = mutable.Queue.empty
      // Only the latest of the waiting writes is sent, so a slow subscriber doesn't pile them up
      if waiting.nonEmpty && d.replaces(waiting.last) then
        val last = waiting.size - 1
        waiting(last) = d
      else
        waiting.enqueue(d)
      Run.Left

  // Call outside the lock
  private def perform(d: RxState.Delivery): Unit =
    d.run match
      case Run.Left   =>
      case Run.Nested =>
        send(d, late = d.catchUp)
      case Run.Outermost =>
        try send(d, late = d.catchUp)
        finally drainAndRelease()

  // One lock covers the empty check and the release, so no delivery gets in between
  private def nextOrRelease(): RxState.Delivery = lock.synchronized {
    if waiting == null || waiting.isEmpty then
      owner = null
      null
    else
      waiting.dequeue()
  }

  private def drainAndRelease(): Unit =
    var fatal: Throwable = null
    var next             = nextOrRelease()
    while next != null do
      try
        send(next, late = true)
      catch
        case e: Throwable =>
          // Release the ownership first, so that other threads can still deliver
          if fatal == null then
            fatal = e
          else if fatal ne e then
            fatal.addSuppressed(e)
      next = nextOrRelease()
    if fatal != null then
      throw fatal

  /**
    * @param late
    *   the value may have been replaced, or the subscribers may have received it, since it was
    *   written: send the current value to those that don't have it
    */
  private def send(d: RxState.Delivery, late: Boolean): Unit =
    if d.cell != null then
      if d.catchUp || node.computedSubscribers.isEmpty then
        val e = d.cell.event
        d.targets
          .foreach { s =>
            if late then
              sendCurrent(s)
            else if canReceive(s, null) then
              s.lastCell = d.cell
              s.send(e)
          }
      else
        RxState.flush(node, d.targets)(sendCurrent)
    if d.end != null then
      // The targets are a snapshot, as a subscriber may unsubscribe while handling the event, e.g.,
      // take(n) cancels its subscription right after the nth value. A subscriber that an earlier
      // one cancelled is skipped: flatMap over the same variable cancels its nested stream before
      // this delivery reaches it
      d.targets
        .foreach { s =>
          if canReceive(s, d.end) then
            // The subscription started after this delivery skipped it for the value. The end must
            // not overtake the value
            if s.behind then
              sendCurrent(s)
            // The value may have made it cancel its subscription
            if !s.cancelled then
              s.send(d.end)
        }
      d.computed.foreach(_.end(node, d.end))

  end send

  private def sendCurrent(s: RxState.Subscriber): Unit =
    if canReceive(s, null) then
      val c    = cell
      val last = s.lastCell
      s.behind = false
      s.lastCell = c
      if c.isNewsAfter(last) then
        s.send(c.event)

  /**
    * False if the subscriber is cancelled, or another thread is still sending it the state. That
    * thread then sends the rest, including `end`.
    */
  private def canReceive(s: RxState.Subscriber, end: RxEvent): Boolean =
    def ready(t: Thread): Boolean = t == null || (t eq Thread.currentThread())
    !s.cancelled && (
      ready(s.starting) ||
        lock.synchronized {
          val r = s.starting == null
          if !r then
            if end == null then
              s.behind = true
            else
              s.missedEnd = end
          r
        }
    )

  /**
    * End this variable with a failure: subscribers receive `OnFailure(e)`.
    */
  override def setException(e: Throwable): Unit = end(OnFailure(e))

  private[rx] override val node: RxState.RootNode =
    new RxState.RootNode:
      override def current: RxState.Cell = cell
      override def terminal: RxEvent     = replayedEnd

end RxVar

/**
  * The variable behind `Rx.future` and `Rx.fromFuture`: None until the future completes, then its
  * value and OnCompletion, or OnFailure. A subscriber that attaches after the future completed
  * still receives that terminal event, so a future that fails before anyone subscribes is not lost.
  */
private[rx] class FutureVar[A] extends RxVar[Option[A]](None):
  def complete(result: Try[A]): Unit =
    RxState.checkWrite()
    result match
      case Success(x) =>
        publish(hasValue = true, Some(x), end = OnCompletion, replayEnd = true)
      case Failure(e) =>
        publish(end = OnFailure(e), replayEnd = true)

/** Who runs a delivery of a variable */
private enum Run:
  // The thread that is delivering, after its current delivery
  case Left
  // This thread, in a delivery it already runs or one that needs no owner
  case Nested
  // This thread, which became the owner
  case Outermost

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
