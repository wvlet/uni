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
import scala.annotation.tailrec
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
  final class Cell(
      val value: Any,
      val error: Throwable = null,
      // For a variable: the number of this write, and of the last forced one up to it
      val seq: Long = 0,
      val forcedSeq: Long = 0
  ):
    /** The next write of the same variable. Call under its lock, so a number never repeats */
    def next(value: Any, forced: Boolean): Cell = Cell(
      value,
      seq = seq + 1,
      forcedSeq =
        if forced then
          seq + 1
        else
          forcedSeq
    )

    /** True if a subscriber that last received `last`, an earlier write, needs this one */
    def isNewsAfter(last: Cell): Boolean =
      (this ne last) && (
        forcedSeq > last.seq || (
          try
            !sameOutcome(last)
          catch
            // A throwing `equals` must not keep the other subscribers from receiving the value
            case NonFatal(_) =>
              true
        )
      )

    def sameOutcome(other: Cell): Boolean =
      // A computed passes on the error of its input as the same instance
      (error eq other.error) && value == other.value

    def event: RxEvent =
      if error == null then
        OnNext(value)
      else
        OnError(error)

  end Cell

  trait Node:
    def current: Cell

    /** The variables this state is derived from */
    def roots: Seq[RootNode]

  /** The part of an [[RxVar]] that computed values use */
  trait RootNode extends Node:
    private val computed = AtomicReference(Vector.empty[ComputedSubscriber])

    // Set once, when a computed is derived from this variable
    @volatile
    private var isInput = false

    override def roots: Seq[RootNode] = Seq(this)

    def markInput(): Unit =
      if !isInput then
        isInput = true

    /**
      * Call after storing a new cell, before any thread can deliver it. Only an input advances the
      * epoch, as a counter shared by every write would make threads that write unrelated variables
      * wait for each other.
      */
    def written(): Unit =
      if isInput then
        epoch.incrementAndGet()

    /** The end replayed to a late subscriber, or null */
    def terminal: RxEvent

    def addComputed(s: ComputedSubscriber): Unit        = computed.updateAndGet(_ :+ s)
    def removeComputed(s: ComputedSubscriber): Unit     = computed.updateAndGet(_.filterNot(_ eq s))
    def computedSubscribers: Vector[ComputedSubscriber] = computed.get()

  end RootNode

  // Counts writes of the variables that computed values derive from. A computed value checked at
  // the current epoch needs no new check
  private val epoch           = AtomicLong(0)
  private val subscriptionIds = AtomicLong(0)

  /** A subscription, ordered by the time it started */
  class Subscriber(val effect: RxEvent => Any):
    val id: Long = subscriptionIds.incrementAndGet()

    @volatile
    var cancelled: Boolean = false

    /** The outcome last sent to this subscriber */
    @volatile
    var lastCell: Cell = null

    /** The thread that is sending a variable's current state to this new subscriber, or null */
    @volatile
    var starting: Thread = null

    /** A value arrived from another thread meanwhile, and hasn't been sent yet */
    @volatile
    var behind: Boolean = false

    /** An end that arrived from another thread meanwhile. Guarded by the variable's lock */
    var missedEnd: RxEvent = null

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

    // Before the first read of the inputs: a writer stores its cell and then checks the mark, so
    // either it advances the epoch or this node reads the new cell
    roots.foreach(_.markInput())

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

  /** The computed value and the deliveries that the current thread is running */
  private class Context:
    var computing: ComputedNode = null
    // The depth of nested deliveries, and the first error to throw when the outermost one ends
    var deliveries: Int   = 0
    var failed: Throwable = null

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

  /**
    * Call `deliver` for the given subscribers of a variable, and deliver to those of the computed
    * values derived from it, in the order they subscribed.
    */
  def flush(n: RootNode, own: Seq[Subscriber])(deliver: Subscriber => Unit): Unit =
    val all =
      own.map(s => s -> (() => deliver(s))) ++
        n.computedSubscribers.map(s => s -> (() => s.deliver()))
    all
      .sortBy(_._1.id)
      .foreach { (s, run) =>
        if !s.cancelled then
          run()
      }

  /**
    * An event of a variable for `targets`: a new value, an end, or a value followed by an end.
    *
    * @param cell
    *   the new value, or null
    * @param end
    *   the end, or null
    * @param catchUp
    *   true if this only completes the start of one subscription
    */
  final class Delivery(
      val cell: Cell,
      val end: RxEvent,
      val targets: Vector[Subscriber],
      // Subscribers of computed values, which receive the end
      val computed: Vector[ComputedSubscriber] = Vector.empty,
      val catchUp: Boolean = false
  ):
    // Set once under the variable's lock, before the thread that stored the event reads it
    private[rx] var run: Run = Run.Left

    /** True if this write makes an earlier one that still waits needless */
    def replaces(d: Delivery): Boolean =
      cell != null && !catchUp && d.cell != null && d.end == null && !d.catchUp

end RxState
