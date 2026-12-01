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

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.implicitNotFound
import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.Future
import scala.util.NotGiven
import scala.util.control.NonFatal

/**
  * State with a current value: an [[RxVar]], an [[RxOptionVar]], or an [[RxComputed]]. These are
  * the inputs that `Rx.computed` accepts.
  */
trait RxState[+A] extends RxOps[A]:
  def get: A
  private[rx] def node: RxState.Node

/**
  * Thrown when the function of `Rx.computed` writes state, or reads state that isn't one of its
  * inputs. It is thrown to the caller of `get`, or to the code that wrote the state after every
  * subscriber was served, rather than sent to subscribers as an `OnError`.
  */
class RxStateException(message: String) extends IllegalStateException(message)

/**
  * Evidence that the body of `Rx.batch` doesn't return asynchronous work, whose later writes would
  * be outside the batch.
  */
@implicitNotFound(
  "Rx.batch covers only writes made before its body returns, but this body returns ${A}. Start asynchronous work outside the batch, and batch the writes made when it finishes."
)
sealed trait RxBatchBody[A]

object RxBatchBody:
  private object instance extends RxBatchBody[Any]

  given synchronous[A](using NotGiven[A <:< RxOps[?]], NotGiven[A <:< Future[?]]): RxBatchBody[A] =
    instance.asInstanceOf[RxBatchBody[A]]

  given nothing: RxBatchBody[Nothing] = instance.asInstanceOf[RxBatchBody[Nothing]]

/**
  * State derived from other state, created with `Rx.computed(a, b)(f)`. `f` runs at most once per
  * change of its inputs, however many subscribers there are. A subscriber receives a value only
  * when it differs from the one it last received, and never a mix of old and new inputs.
  *
  * It holds no subscription of its own, so there is nothing to dispose of.
  */
final class RxComputed[+A] private[rx] (inputs: Seq[RxState[?]], f: Seq[Any] => A)
    extends Rx[A]
    with RxState[A]:
  import RxState.*

  private[rx] override val node: ComputedNode = ComputedNode(inputs.map(_.node), f)

  override def toString: String       = "RxComputed"
  override def parents: Seq[RxOps[?]] = inputs

  /**
    * The value for the current inputs. Rethrows the exception of `f`.
    */
  override def get: A =
    checkRead(node)
    val cell = node.current
    if cell.error != null then
      throw cell.error
    cell.value.asInstanceOf[A]

  private[rx] def foreachEvent(effect: RxEvent => Any): Cancelable =
    checkRead(node)
    val s = ComputedSubscriber(node, effect)
    // Register first: a write from here on is seen either by the first delivery or by its writer
    node.roots.foreach(_.addComputed(s))
    try
      delivering {
        s.deliver()
        node
          .roots
          .foreach { r =>
            val t = r.terminal
            if t != null then
              s.end(r, t)
          }
      }
    catch
      case e: Throwable =>
        s.cancel()
        throw e
    Cancelable(() => s.cancel())

end RxComputed

private[rx] object RxState:

  /**
    * One written or computed outcome. Its identity is the version of the state: a write always
    * stores a new cell, so a reader can tell whether the state was written since.
    */
  final class Cell(val value: Any, val error: Throwable = null):
    def sameOutcome(other: Cell): Boolean =
      // A computed passes on the error of its input as the same instance
      (error eq other.error) && value == other.value

    def event: RxEvent =
      if error == null then
        OnNext(value)
      else
        ResumableError(error)

  trait Node:
    def current: Cell

    /** The variables this state is derived from */
    def roots: Seq[RootNode]

  /** The part of an [[RxVar]] that computed values use */
  trait RootNode extends Node:
    private val computed = AtomicReference(Vector.empty[ComputedSubscriber])

    override def roots: Seq[RootNode] = Seq(this)

    /** The end replayed to a late subscriber, or null */
    def terminal: RxEvent

    /** Subscribers of this variable alone, each with the delivery to make */
    def ownSubscribers: Seq[Subscriber]
    def deliver(s: Subscriber, forced: Boolean): Unit
    def propagateEnd(e: RxEvent): Unit

    def addComputed(s: ComputedSubscriber): Unit     = computed.updateAndGet(_ :+ s)
    def removeComputed(s: ComputedSubscriber): Unit  = computed.updateAndGet(_.filterNot(_ eq s))
    def computedSubscribers: Seq[ComputedSubscriber] = computed.get()

  // Counts writes of any state. A computed value checked at the current epoch needs no new check
  private val epoch           = AtomicLong(0)
  private val subscriptionIds = AtomicLong(0)

  def written(): Unit = epoch.incrementAndGet()

  /** A subscription, ordered by the time it started */
  class Subscriber(val effect: RxEvent => Any):
    val id: Long = subscriptionIds.incrementAndGet()

    @volatile
    var cancelled: Boolean = false

    /** The outcome last sent to this subscriber */
    @volatile
    var lastCell: Cell = null

    /** Send an event. An exception of the handler is reported to the subscriber itself. */
    def send(e: RxEvent): Unit =
      try
        effect(e)
      catch
        case e: RxStateException =>
          report(e)
        case NonFatal(e) =>
          // A subscriber's handler threw: report it to that subscriber as an error. If it throws
          // again, log it, so the other subscribers still receive the event
          try
            effect(OnError(e))
          catch
            case NonFatal(e2) =>
              RxRunner.reportUnhandled(e2)

  end Subscriber

  final class ComputedSubscriber(source: ComputedNode, effect: RxEvent => Any)
      extends Subscriber(effect):
    // The number of deliveries asked for. The caller that raises it from 0 makes all of them, so
    // calls to the subscriber never overlap, and no lock is held during a call
    private val requests    = AtomicInteger(0)
    private val endedRoots  = AtomicReference(Set.empty[RootNode])
    private val terminalRef = AtomicReference[RxEvent](null)

    def deliver(): Unit =
      if requests.getAndIncrement() == 0 then
        try
          deliverRequested()
        catch
          case e: Throwable =>
            requests.set(0)
            throw e

    @tailrec
    private def deliverRequested(): Unit =
      val n = requests.get()
      // Read before the value: the end follows every value written before it
      val end = terminalRef.get()
      if !cancelled then
        try
          val cell = source.current
          val last = lastCell
          if cell ne last then
            lastCell = cell
            if last == null || !cell.sameOutcome(last) then
              send(cell.event)
        catch
          // Misuse, or a throwing `equals`. Go on, as an end or another thread's request may follow
          case NonFatal(e) =>
            report(e)
      if end != null && !cancelled then
        cancel()
        send(end)
      if !requests.compareAndSet(n, 0) then
        deliverRequested()

    /** An input ended. A failure ends this subscription, and so does the last completion. */
    def end(root: RootNode, e: RxEvent): Unit =
      val ended = endedRoots.updateAndGet(_ + root)
      if e != OnCompletion || source.roots.forall(ended.contains) then
        terminalRef.compareAndSet(null, e)
        deliver()

    def cancel(): Unit =
      cancelled = true
      source.roots.foreach(_.removeComputed(this))

  end ComputedSubscriber

  /**
    * The cached value of a computed. It is checked when read, so it needs no subscription to its
    * inputs: the value is current while each input still has the cell it was computed from.
    */
  final class ComputedNode(val inputs: Seq[Node], f: Seq[Any] => Any) extends Node:
    private class Cached(val inputCells: Seq[Cell], val cell: Cell, val checkedAt: Long)

    private val cache = AtomicReference[Cached](null)

    override val roots: Seq[RootNode] = inputs.flatMap(_.roots).distinct

    private def same(a: Seq[Cell], b: Seq[Cell]): Boolean = a.corresponds(b)(_ eq _)

    override def current: Cell = read()

    @tailrec
    private def read(): Cell =
      val c   = cache.get()
      val now = epoch.get()
      if c != null && c.checkedAt == now then
        c.cell
      else
        val cells = inputs.map(_.current)
        if c != null && same(cells, c.inputCells) then
          cache.compareAndSet(c, Cached(cells, c.cell, now))
          c.cell
        else
          val computed = compute(cells)
          val cell     =
            if c != null && computed.sameOutcome(c.cell) then
              c.cell
            else
              computed
          // Keep the result only if no input changed meanwhile and no other thread stored one, so an
          // older result never replaces a newer one
          if same(cells, inputs.map(_.current)) && cache.compareAndSet(c, Cached(cells, cell, now))
          then
            cell
          else
            read()

    private def compute(cells: Seq[Cell]): Cell =
      cells.find(_.error != null) match
        case Some(failed) =>
          Cell(null, failed.error)
        case None =>
          val ctx   = context.get()
          val outer = ctx.computing
          ctx.computing = this
          try
            Cell(f(cells.map(_.value)))
          catch
            case e: RxStateException =>
              throw e
            case NonFatal(e) =>
              Cell(null, e)
          finally
            ctx.computing = outer

  end ComputedNode

  /** The computed value and the batch that the current thread is running */
  private class Context:
    var computing: ComputedNode = null
    var inBatch: Boolean        = false
    // The depth of nested deliveries, and the first error to throw when the outermost one ends
    var deliveries: Int   = 0
    var failed: Throwable = null
    // Variables written in the batch, and whether a write was forced
    val written = mutable.LinkedHashMap.empty[RootNode, Boolean]
    val ended   = mutable.ListBuffer.empty[(RootNode, RxEvent)]

  // Not ThreadLocal.withInitial, which Scala.js doesn't have
  private val context: ThreadLocal[Context] =
    new ThreadLocal[Context]:
      override def initialValue(): Context = Context()

  /** Throw `e` to the caller of the outermost delivery, once every subscriber was served */
  private def report(e: Throwable): Unit =
    val ctx = context.get()
    if ctx.failed == null then
      ctx.failed = e

  def delivering(body: => Unit): Unit =
    val ctx = context.get()
    ctx.deliveries += 1
    try body
    finally ctx.deliveries -= 1
    if ctx.deliveries == 0 && ctx.failed != null then
      val e = ctx.failed
      ctx.failed = null
      throw e

  def checkRead(n: Node): Unit =
    val c = context.get().computing
    if c != null && !c.inputs.exists(_ eq n) then
      throw RxStateException(
        "The function of Rx.computed read state that is not one of its inputs. Add it to the inputs"
      )

  def checkWrite(): Unit =
    if context.get().computing != null then
      throw RxStateException(
        "The function of Rx.computed wrote state. It must only compute a value"
      )

  /** Returns true when a batch took the write */
  def deferWrite(n: RootNode, forced: Boolean): Boolean =
    val ctx = context.get()
    if ctx.inBatch then
      ctx.written(n) = forced || ctx.written.getOrElse(n, false)
    ctx.inBatch

  /** Returns true when a batch took the end of the variable */
  def deferEnd(n: RootNode, e: RxEvent): Boolean =
    val ctx = context.get()
    if ctx.inBatch then
      ctx.ended += n -> e
    ctx.inBatch

  def batch[A](body: => A): A =
    val ctx = context.get()
    if ctx.inBatch then
      body
    else
      ctx.inBatch = true
      val result =
        try
          Right(body)
        catch
          case e: Throwable =>
            Left(e)
      ctx.inBatch = false
      val written = ctx.written.toSeq
      val ended   = ctx.ended.toList
      ctx.written.clear()
      ctx.ended.clear()
      try
        delivering {
          flush(written)
          ended.foreach((n, e) => n.propagateEnd(e))
        }
      catch
        case e: Throwable if result.isLeft =>
          result.left.foreach(_.addSuppressed(e))
      result.fold(e => throw e, identity)

  /**
    * Deliver the current values to every subscriber of the variables and of the computed values
    * derived from them, in the order they subscribed. A subscriber that already has the current
    * value is skipped.
    */
  def flush(written: Seq[(RootNode, Boolean)]): Unit =
    val own =
      for
        (n, forced) <- written
        s           <- n.ownSubscribers
      yield s -> (() => n.deliver(s, forced))
    val computed = written
      .flatMap((n, _) => n.computedSubscribers)
      .distinct
      .map(s => s -> (() => s.deliver()))
    (own ++ computed)
      .sortBy(_._1.id)
      .foreach { (s, deliver) =>
        if !s.cancelled then
          deliver()
      }

end RxState
