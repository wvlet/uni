package wvlet.uni.rx

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.log.LogSupport
import wvlet.uni.util.ExceptionUtil
import wvlet.uni.util.Result

import scala.annotation.tailrec
import scala.collection.immutable.Queue
import scala.collection.mutable
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

/**
  * States for propagating the result of the downstream operators.
  *
  * TODO: Add a state for telling how many elements can be received in downstream operators for
  * implementing back-pressure
  */
sealed trait RxResult:
  def toContinue: Boolean
  def &&(other: RxResult): RxResult =
    if this.toContinue && other.toContinue then
      RxResult.Continue
    else
      RxResult.Stop

object RxResult:
  object Continue extends RxResult:
    override def toContinue: Boolean = true

  object Stop extends RxResult:
    override def toContinue: Boolean = false

object RxRunner extends LogSupport:

  // One runner for every entry point: OnError passes, and OnCompletion or OnFailure ends a stream
  private val runner = RxRunner()

  /** An event that arrived during a delivery */
  private[rx] class QueuedEvent(val ev: RxEvent):
    // Set for a re-entrant event, whose caller takes the answer or the exception. Only the owner
    // thread uses these
    var reentrant         = false
    var answer: RxResult  = null
    var thrown: Throwable = null

  // Used by join and zip
  // The index of the check that runs once all inputs are subscribed
  private val JoinAllSubscribed = -1

  private[rx] class JoinQueued(val index: Int, ev: RxEvent) extends QueuedEvent(ev)

  // What to send for an event
  private enum JoinOutput:
    case Nothing
    case Completion
    case Values(values: Seq[Any])
    case Errors(errors: List[Throwable], failed: Boolean)

    def isValue: Boolean = this.isInstanceOf[JoinOutput.Values]

  private def isError(ev: RxEvent): Boolean =
    ev match
      case _: OnError | _: OnFailure =>
        true
      case _ =>
        false

  /**
    * Run until the first error or the end. The effect receives each value, then the end: an error
    * ends the run and arrives as `OnFailure(e)`, so the effect never sees an `OnError`.
    */
  def run[A, U](rx: RxOps[A])(effect: RxRunEvent => U): Cancelable =
    // The first error or end is the end of the run: later events are dropped
    val ended = AtomicBoolean(false)
    tracked(runner, rx, "run", endsAtError = true) { ev =>
      if ended.get() then
        RxResult.Stop
      else
        ev match
          case v: OnNext =>
            effect(v)
            RxResult.Continue
          case other =>
            if ended.compareAndSet(false, true) then
              effect(toTerminal(other))
            RxResult.Stop
    }

  // Scala.js has no ThreadLocal.withInitial
  private val readingOnDemand: ThreadLocal[Boolean] =
    new ThreadLocal[Boolean]:
      override def initialValue(): Boolean = false

  /**
    * Run `body`, which delivers the values of a source that takes the next one only after the
    * delivery returns.
    */
  private[uni] def onDemand[A](body: => A): A =
    val outer = readingOnDemand.get()
    readingOnDemand.set(true)
    try body
    finally readingOnDemand.set(outer)

  /**
    * Whether an effect may block this thread to hold its source back. False on a thread that only
    * pushes a value, such as the timer thread or a caller of `RxVar.:=`, which others wait for.
    */
  private[uni] def isOnDemand: Boolean = readingOnDemand.get()

  /**
    * [[run]] whose effect can cancel the run while `rx` is still being subscribed. A source that
    * emits synchronously returns from `run` only at its end, so the `Cancelable` that `run` returns
    * comes too late to stop it. `start` gets the `Cancelable` before anything is subscribed. After
    * a cancel, the effect gets no more events.
    */
  private[uni] def runCancelable[A, U](rx: RxOps[A])(
      start: Cancelable => RxRunEvent => U
  ): Cancelable = runCancelable(rx, null)(start)

  /**
    * [[runCancelable]] whose effect can hold the sources of `rx` back: a source that can wait reads
    * its next element only while `valve` is open.
    */
  private[uni] def runCancelable[A, U](rx: RxOps[A], valve: RxValve)(
      start: Cancelable => RxRunEvent => U
  ): Cancelable =
    val cancelled    = AtomicBoolean(false)
    val sources      = EarlySources(null)
    val upstream     = AtomicReference[Cancelable](Cancelable.empty)
    val subscription = Cancelable { () =>
      cancelled.set(true)
      try sources.fire()
      finally upstream.getAndSet(Cancelable.empty).cancel
    }
    val effect = start(subscription)
    val ended  = AtomicBoolean(false)
    upstream.set(
      tracked(RxRunner(sources, valve, null), rx, "run", endsAtError = true) { ev =>
        if cancelled.get() || ended.get() then
          RxResult.Stop
        else
          ev match
            case v: OnNext =>
              effect(v)
              if cancelled.get() then
                RxResult.Stop
              else
                RxResult.Continue
            case other =>
              if ended.compareAndSet(false, true) then
                effect(toTerminal(other))
              RxResult.Stop
      }
    )
    // Cancelled before the upstream was known
    if cancelled.get() then
      upstream.getAndSet(Cancelable.empty).cancel
    subscription

  end runCancelable

  /**
    * Run until the first event is observed. Only the first event (OnNext, OnCompletion, or
    * OnFailure, which an error arrives as) is passed to the effect: some sources (e.g., RxVar,
    * Rx.single) keep emitting after the downstream returns Stop, and later events are dropped here.
    * The upstream subscription is not cancelled, so its own completion still drives operators such
    * as concat.
    */
  def runOnce[A, U](rx: RxOps[A])(effect: RxRunEvent => U): Cancelable =
    val observed = AtomicBoolean(false)
    tracked(runner, rx, "runOnce", endsAtError = true) { ev =>
      if observed.compareAndSet(false, true) then
        effect(toTerminal(ev))
      RxResult.Stop
    }

  /**
    * Keep running after an error, which arrives as `OnError(e)`, until the end (`OnCompletion` or
    * `OnFailure`) or a cancel.
    */
  def runContinuously[A, U](rx: RxOps[A])(effect: RxEvent => U): Cancelable =
    // An end (OnEnd) ends the stream: a source that keeps emitting after it is not followed
    val ended = AtomicBoolean(false)
    tracked(runner, rx, "runContinuously") { ev =>
      if ended.get() then
        RxResult.Stop
      else
        ev match
          case v @ OnNext(_) =>
            effect(v)
            RxResult.Continue
          case c: OnEnd =>
            if ended.compareAndSet(false, true) then
              effect(c)
            RxResult.Stop
          case other =>
            // The stream continues past an error
            effect(other)
            RxResult.Continue
    }

  /**
    * The event as `run` and `runOnce` deliver it: they stop at the first error, so it is the
    * stream's end, `OnFailure(e)` (R3's `OnErrorResumeAsFailure`).
    */
  private def toTerminal(ev: RxEvent): RxRunEvent =
    ev match
      case n: OnNext =>
        n
      case end: OnEnd =>
        end
      case OnError(e) =>
        OnFailure(e)

  /**
    * Report an error that a values-only subscriber (`subscribe`, `runContinuously(f)`,
    * `RxVar.foreach`) has no way to handle. It is logged, not thrown: a throw would reach whatever
    * code sent the event, such as the caller of `:=` or `setException`, or another thread.
    */
  private[rx] def reportUnhandled(e: Throwable): Unit = warn(
    s"Unhandled error in an Rx subscription: ${e.getMessage}",
    e
  )

  /**
    * Run `rx` and report the subscription to the active [[RxTracker]]s. The subscription ends on
    * cancel, on `OnCompletion` or `OnFailure`, or (for `run` and `runOnce`) on the first error.
    */
  private def tracked[A](
      runner: RxRunner,
      rx: RxOps[A],
      mode: String,
      endsAtError: Boolean = false
  )(effect: RxEvent => RxResult): Cancelable =
    val handle = RxTracker.onSubscribe(rx, mode)
    if handle == null then
      runner.run(rx)(effect)
    else
      val c =
        runner.run(rx) { ev =>
          ev match
            case OnNext(_) =>
              effect(ev)
            case OnError(_) if !endsAtError =>
              effect(ev)
            case _ =>
              // The end of the stream, or an error that ends a run
              try effect(ev)
              finally handle.release()
        }
      Cancelable { () =>
        try c.cancel
        finally handle.release()
      }

  /**
    * The sources that a `timeout` or [[runCancelable]] must be able to cancel while they are being
    * subscribed. Subscribing to one may block the thread, so its `Cancelable` is not returned in
    * time.
    */
  private class EarlySources(parent: EarlySources):
    private var open  = true
    private var fired = false
    // In subscription order, so that fire() cancels an input before the nested stream it feeds.
    // Otherwise a thread that the nested stream releases goes on to the input's next value
    private val sources = mutable.LinkedHashSet.empty[Cancelable]

    /** Register a source before reading from it */
    def add(c: Cancelable): Unit =
      if parent != null then
        parent.add(c)
      val cancelNow = synchronized {
        if open then
          sources += c
        fired
      }
      if cancelNow then
        c.cancel

    /** The source ended or was cancelled, so a long run doesn't accumulate finished sources */
    def remove(c: Cancelable): Unit =
      if parent != null then
        parent.remove(c)
      synchronized {
        sources -= c
      }

    /** The first event arrived, or the subscription was cancelled */
    def close(): Unit = synchronized {
      open = false
      sources.clear()
    }

    /** Cancel the sources, and every one subscribed from now on */
    def fire(): Unit =
      val toCancel = synchronized {
        val cs = sources.toList
        open = false
        fired = true
        sources.clear()
        cs
      }
      toCancel.foreach { c =>
        try
          c.cancel
        catch
          case NonFatal(e) =>
            reportUnhandled(e)
      }

  end EarlySources

  /** The subscription of a source that may start later. It doesn't start after a cancel */
  private class LateCancelable extends Cancelable:
    private var cancelled     = false
    private var c: Cancelable = Cancelable.empty

    def set(subscribe: => Cancelable): Unit =
      if !synchronized(cancelled) then
        val started   = subscribe
        val cancelNow = synchronized {
          c = started
          cancelled
        }
        if cancelNow then
          started.cancel

    override def cancel: Unit =
      val current = synchronized {
        cancelled = true
        c
      }
      current.cancel

  /**
    * Delays the release of a `bracket` until nothing in its body needs the resource any more. A
    * nested `bracket` or iterator holds the scope from its start until it has released its own
    * resource.
    */
  private class ReleaseScope:
    // Guarded by this
    private var claimed             = false
    private var holds               = 0
    private var waiting: () => Unit = null

    def hold(): Unit = synchronized {
      holds += 1
    }

    def unhold(): Unit =
      val next = synchronized {
        holds -= 1
        if holds == 0 then
          val c = waiting
          waiting = null
          c
        else
          null
      }
      if next != null then
        next()

    /** Run `cleanup` once nothing holds this scope. Only the first call has an effect */
    def release(cleanup: () => Unit): Unit =
      val runNow = synchronized {
        val first = !claimed
        claimed = true
        if first && holds > 0 then
          waiting = cleanup
        first && holds == 0
      }
      if runNow then
        cleanup()

  end ReleaseScope

end RxRunner

/**
  * Runs Rx operator chains with one semantics: `OnError` reports an error the stream continues
  * past, and `OnCompletion` or `OnFailure` ends the stream (see `docs/rx/events.md`). A downstream
  * `Stop` means the downstream wants nothing more: `runContinuously` answers `Continue` to an
  * error, and `run` / `runOnce` answer `Stop` to the event that ends their run.
  *
  * @param early
  *   the `timeout`s or cancelable run that must reach a source which blocks while it is being
  *   subscribed, or null
  * @param valve
  *   holds the sources back while the downstream is full, or null
  * @param scope
  *   the innermost `bracket` that this runs in, or null
  */
class RxRunner private (early: RxRunner.EarlySources, valve: RxValve, scope: RxRunner.ReleaseScope)
    extends LogSupport:
  runner =>

  def this() = this(null, null, null)

  import Rx.*
  import RxRunner.JoinAllSubscribed
  import RxRunner.JoinOutput
  import RxRunner.JoinQueued
  import RxRunner.QueuedEvent
  import RxRunner.isError

  /** Subscribe once the valve is open */
  private def whenOpen(subscribe: => Cancelable): Cancelable =
    if valve == null then
      subscribe
    else
      val c               = RxRunner.LateCancelable()
      def attempt(): Unit =
        if !valve.await(() => attempt()) then
          c.set(subscribe)
      attempt()
      c

  /** True if the source must stop here. The valve then calls `resume` later */
  private def paused(resume: () => Unit): Boolean = valve != null && valve.await(resume)

  private def withValve(v: RxValve): RxRunner =
    if v == null then
      this
    else
      RxRunner(early, v, scope)

  /**
    * The input of an operator whose next event replaces the nested stream that an earlier one
    * started. While the nested stream is paused by a valve further down, the events wait here, as
    * they would behind a blocked thread, and the sources of the input pause.
    */
  private class HeldInput(process: RxEvent => RxResult):
    private val inputValve: RxValve =
      if valve == null then
        null
      else
        RxValve(valve)

    // The valve of the latest nested stream
    @volatile
    private var nestedValve: RxValve = null

    // The fields below are guarded by this. Valves may be locked under it
    private val waiting = mutable.Queue.empty[RxEvent]
    private var holding = false

    def subscribe(in: RxOps[?]): Cancelable = withValve(inputValve).run(in)(receive(_))

    /** The runner for a nested stream that `process` starts */
    def nestedRunner(): RxRunner =
      if valve != null then
        nestedValve = RxValve(valve)
      withValve(nestedValve)

    private def receive(ev: RxEvent): RxResult =
      if valve == null then
        process(ev)
      else
        // The nested stream may have been paused since the last event, by a timer's value of its own
        hold()
        val held = synchronized {
          if holding then
            waiting.enqueue(ev)
          holding
        }
        if held then
          RxResult.Continue
        else
          try process(ev)
          finally hold()

    private def isNestedPaused: Boolean =
      val v = nestedValve
      v != null && v.isBusy

    private def hold(): Unit =
      if isNestedPaused then
        val first = synchronized {
          val first = !holding
          holding = true
          inputValve.close()
          first
        }
        if first && !nestedValve.whenIdle(() => release()) then
          release()

    /** Process the events that waited, until one starts a stream that is paused, too */
    private def release(): Unit =
      var ev = next()
      while ev != null do
        try
          process(ev)
        catch
          case NonFatal(e) =>
            RxRunner.reportUnhandled(e)
        if isNestedPaused && nestedValve.whenIdle(() => release()) then
          ev = null
        else
          ev = next()

    private def next(): RxEvent =
      val ev = synchronized {
        if waiting.nonEmpty then
          waiting.dequeue()
        else
          holding = false
          inputValve.open()
          null
      }
      if ev == null then
        inputValve.resume()
      ev

  end HeldInput

  /**
    * Build an executable chain of Rx operators. The resulting chain will be registered as a
    * subscriber to the root node (see RxVar.foreach). If the root value changes, the effect code
    * block will be executed.
    *
    * @param rx
    * @param effect
    *   a function to process the generated RxEvent. This function must return [[RxResult.Continue]]
    *   when the downstream operator can receive further events. After an end (`OnCompletion` or
    *   `OnFailure`), or when the sink wants nothing more, it must return [[RxResult.Stop]].
    * @tparam A
    */
  def run[A](rx: RxOps[A])(effect: RxEvent => RxResult): Cancelable =
    rx match
      case MapOp(in, f) =>
        run(in) {
          case OnNext(v) =>
            Try(f.asInstanceOf[Any => A](v)) match
              case Success(x) =>
                effect(OnNext(x))
              case Failure(e) =>
                effect(OnError(e))
          case other =>
            effect(other)
        }
      case FlatMapOp(in, f) =>
        val func     = f.asInstanceOf[Any => RxOps[?]]
        val switcher = NestedSwitch(effect)
        switcher.subscribeInput(in) {
          case OnNext(x) =>
            // A new input value replaces the previous nested stream, even when f throws
            switcher.cancelNested()
            Try(func(x)) match
              case Success(rxb) =>
                switcher.subscribeNested(rxb)
              case Failure(e) =>
                switcher.tracker.dropNested()
                switcher.emit(OnError(e))
          case end: OnFailure =>
            switcher.fail(end)
          case OnCompletion =>
            switcher.completeInput()
          case other =>
            switcher.emit(other)
        }
      case FilterOp(in, cond) =>
        run(in) { ev =>
          ev match
            case OnNext(x) =>
              Try(cond.asInstanceOf[A => Boolean](x.asInstanceOf[A])) match
                case Success(true) =>
                  effect(OnNext(x))
                case Success(false) =>
                  // Skip the rejected value. OnCompletion is reported only when the upstream
                  // completes; emitting it here would end runOnce/await (and trigger concat) before
                  // a later value, e.g. a pending Rx.future, arrives
                  RxResult.Continue
                case Failure(e) =>
                  effect(OnError(e))
            case other =>
              effect(other)
        }
      case TransformOp(in, f) =>
        val tryFunc = f.asInstanceOf[Try[?] => ?]
        run(in) { ev =>
          ev match
            case OnNext(x) =>
              Try(tryFunc(Success(x))) match
                case Success(x) =>
                  effect(OnNext(x))
                case Failure(e) =>
                  effect(OnError(e))
            case OnError(e) =>
              Try(tryFunc(Failure(e))) match
                case Success(x) =>
                  effect(OnNext(x))
                case Failure(e2) =>
                  effect(OnError(e2))
            case OnFailure(e) =>
              // The stream ended with a failure: emit the transformed value, then complete
              Try(tryFunc(Failure(e))) match
                case Success(x) =>
                  // Complete unless the downstream stopped
                  val r = effect(OnNext(x))
                  if r.toContinue then
                    effect(OnCompletion)
                  else
                    r
                case Failure(e2) =>
                  effect(OnFailure(e2))
            case other =>
              effect(other)
        }
      case TransformTryOp(in, f) =>
        // The function may throw instead of returning a Failure
        def tryFunc(t: Try[?]): Try[?] = Try(f.asInstanceOf[Try[?] => Try[?]](t)).flatten
        run(in) { ev =>
          ev match
            case OnNext(x) =>
              tryFunc(Success(x)) match
                case Success(x) =>
                  effect(OnNext(x))
                case Failure(e) =>
                  effect(OnError(e))
            case OnError(e) =>
              tryFunc(Failure(e)) match
                case Success(x) =>
                  effect(OnNext(x))
                case Failure(e2) =>
                  effect(OnError(e2))
            case OnFailure(e) =>
              tryFunc(Failure(e)) match
                case Success(x) =>
                  // Complete unless the downstream stopped
                  val r = effect(OnNext(x))
                  if r.toContinue then
                    effect(OnCompletion)
                  else
                    r
                case Failure(e2) =>
                  effect(OnFailure(e2))
            case other =>
              effect(other)
        }
      case TransformRxOp(in, f) =>
        val tryFunc  = f.asInstanceOf[Try[?] => RxOps[?]]
        val switcher = NestedSwitch(effect)
        // Call f: Try[?] => Rx[?] using the input
        switcher.subscribeInput(in) {
          case OnNext(x) =>
            // A new input value replaces the previous nested stream, even when f throws
            switcher.cancelNested()
            Try(tryFunc(Success(x))) match
              case Success(rxb) =>
                switcher.subscribeNested(rxb)
              case Failure(e) =>
                switcher.tracker.dropNested()
                switcher.emit(OnError(e))
          case OnError(e) =>
            Try(tryFunc(Failure(e))) match
              case Success(rxb) =>
                // The input continues past an error, so it does not complete here
                switcher.subscribeNested(rxb)
              case Failure(e2) =>
                switcher.emit(OnError(e2))
          case OnFailure(e) =>
            Try(tryFunc(Failure(e))) match
              case Success(rxb) =>
                val result = switcher.subscribeNested(rxb)
                // An OnFailure ends the input, so complete once the nested stream built
                // from it ends
                if !result.toContinue then
                  result
                else
                  switcher.completeInput()
              case Failure(e2) =>
                switcher.fail(OnFailure(e2))
          case OnCompletion =>
            switcher.completeInput()
        }
      case ConcatOp(first, next) =>
        // Read by a cancel, which may come from another thread
        @volatile
        var c1        = Cancelable.empty
        val cancelled = AtomicBoolean(false)
        val c2        =
          run(first) {
            case OnCompletion =>
              var toContinue: RxResult = RxResult.Continue
              // Properly cancel the effect if this operator is evaluated before
              c1.cancel
              c1 = whenOpen {
                run(next) { ev =>
                  toContinue = effect(ev)
                  toContinue
                }
              }
              if cancelled.get() then
                c1.cancel
              toContinue
            case other =>
              effect(other)
          }
        Cancelable { () =>
          cancelled.set(true)
          c1.cancel;
          c2.cancel
        }
      case ScanOp(in, init, f) =>
        var acc: Any = init
        run(in) {
          case OnNext(v) =>
            Try(f.asInstanceOf[(Any, Any) => Any](acc, v)) match
              case Success(x) =>
                acc = x
                effect(OnNext(x))
              case Failure(e) =>
                effect(OnError(e))
          case other =>
            effect(other)
        }
      case ChangesOp(in, key) =>
        var lastKey: Option[Any] = None
        run(in) {
          case next @ OnNext(v) =>
            Try(key.asInstanceOf[Any => Any](v)) match
              case Success(k) =>
                if lastKey.contains(k) then
                  RxResult.Continue
                else
                  // Set before the effect, which may update the source again
                  lastKey = Some(k)
                  effect(next)
              case Failure(e) =>
                effect(OnError(e))
          case other =>
            effect(other)
        }
      case SplitOp(in, key) =>
        val keyOf                      = key.asInstanceOf[Any => Any]
        var rows                       = Map.empty[Any, RxVar[Any]]
        var lastKeys: Option[Seq[Any]] = None
        var stopped                    = false
        def stopRows(): Unit           =
          if !stopped then
            stopped = true
            val toStop = rows.values
            rows = Map.empty
            toStop.foreach(_.stop())

        val c =
          run(in) {
            case _ if stopped =>
              RxResult.Stop
            case OnNext(v) =>
              // Keep the first item of each key, in list order
              Try {
                val firstItems = mutable.LinkedHashMap.empty[Any, Any]
                v.asInstanceOf[Seq[Any]]
                  .foreach { a =>
                    val k = keyOf(a)
                    if !firstItems.contains(k) then
                      firstItems(k) = a
                  }
                firstItems
              } match
                case Failure(e) =>
                  effect(OnError(e))
                case Success(firstItems) =>
                  val pairs = firstItems
                    .toSeq
                    .map { (k, a) =>
                      rows.get(k) match
                        case Some(row) =>
                          // Emits only when the value differs
                          row := a
                          (k, row)
                        case None =>
                          (k, RxVar[Any](a))
                    }
                  val next = pairs.toMap
                  val left = rows.collect {
                    case (k, row) if !next.contains(k) =>
                      row
                  }
                  rows = next
                  val keys = pairs.map(_._1)
                  // Stop removed rows after the new list is emitted, so the list never holds a
                  // completed row. They are no longer in `rows`, so stop them even if the
                  // downstream throws.
                  try
                    if lastKeys.contains(keys) then
                      RxResult.Continue
                    else
                      lastKeys = Some(keys)
                      effect(OnNext(pairs))
                  finally left.foreach(_.stop())
            case OnCompletion =>
              stopRows()
              effect(OnCompletion)
            case other =>
              effect(other)
          }
        Cancelable { () =>
          c.cancel
          stopRows()
        }
      case LastOp(in) =>
        var last: Option[A] = None
        run(in) {
          case OnNext(v) =>
            last = Some(v.asInstanceOf[A])
            RxResult.Continue
          case err @ OnError(e) =>
            effect(err)
          case err @ OnFailure(e) =>
            effect(err)
          case OnCompletion =>
            sendOnly(last, effect)
        }
      case cache @ CacheOp(in, lastValue, lastUpdatedNanos, _, ticker) =>
        lastValue match
          case Some(v) =>
            val currentNanos         = ticker.currentNanos
            val nanosSinceLastUpdate = currentNanos - lastUpdatedNanos
            val isExpired            = cache
              .expirationAfterWriteNanos
              .map(expireNanos => expireNanos <= nanosSinceLastUpdate)
              .getOrElse(false)
            if !isExpired then
              effect(OnNext(v))
          case None =>
        run(in) {
          case OnNext(v) =>
            cache.asInstanceOf[CacheOp[A]].lastValue = Some(v.asInstanceOf[A])
            cache.lastUpdatedNanos = ticker.currentNanos
            effect(OnNext(v))
          case other =>
            effect(other)
        }
      case TakeOp(in, n) =>
        if n <= 0 then
          effect(OnCompletion)
          Cancelable.empty
        else
          var count = 0L
          takeThrough(in, effect) { _ =>
            count += 1
            count >= n
          }
      case TakeThroughOp(in, isLast) =>
        takeThrough(in, effect)(isLast.asInstanceOf[Any => Boolean])
      case IntervalOp(interval, unit, time) =>
        val intervalMillis = TimeUnit.MILLISECONDS.convert(interval, unit).max(1)
        val stopped        = AtomicBoolean(false)
        var lastNanos      = time.currentNanos
        var timer          = Cancelable.empty
        timer =
          time.schedulePeriodically(intervalMillis, intervalMillis) {
            if !stopped.get() then
              val now     = time.currentNanos
              val elapsed = TimeUnit.NANOSECONDS.toMillis(now - lastNanos)
              lastNanos = now
              if !effect(OnNext(elapsed)).toContinue then
                stopped.set(true)
                timer.cancel
          }
        Cancelable { () =>
          stopped.set(true)
          timer.cancel
        }
      case TimerOp(interval, unit, time) =>
        val delayMillis = TimeUnit.MILLISECONDS.convert(interval, unit).max(1)
        time.scheduleOnce(delayMillis) {
          sendOnly(0L, effect)
        }
      case EveryFrameOp(frames) =>
        val stopped             = AtomicBoolean(false)
        var frameNumber         = 0L
        var nextFrame           = Cancelable.empty
        def requestNext(): Unit =
          nextFrame = frames.requestFrame {
            if !stopped.get() then
              val n = frameNumber
              frameNumber += 1
              if effect(OnNext(n)).toContinue then
                requestNext()
              else
                stopped.set(true)
          }
        requestNext()
        Cancelable { () =>
          stopped.set(true)
          nextFrame.cancel
        }
      case NextFrameOp(frames) =>
        frames.requestFrame {
          Try(effect(OnNext(()))) match
            case Success(c) =>
              if c.toContinue then
                effect(OnCompletion)
            case Failure(e) =>
              failOnly(e, effect)
        }
      case SampleFrameOp(in, frames) =>
        sampleFrame(in, frames)(effect)
      case ThrottleFirstOp(in, interval, unit, time) =>
        var hasEmitted          = false
        var lastUpdateTimeNanos = 0L
        run(in) {
          case next @ OnNext(v) =>
            val currentTimeNanos = time.currentNanos
            val elapsed = unit.convert(currentTimeNanos - lastUpdateTimeNanos, TimeUnit.NANOSECONDS)
            if !hasEmitted || elapsed >= interval then
              hasEmitted = true
              lastUpdateTimeNanos = currentTimeNanos
              effect(next)
            else
              // Do not emit the value, but continue the subscription
              RxResult.Continue
          case other =>
            effect(other)
        }
      case ThrottleLastOp(in, interval, unit, time) =>
        throttleLast(in, TimeUnit.MILLISECONDS.convert(interval, unit).max(1), time)(effect)
      case DebounceOp(in, quietTime, unit, time) =>
        debounce(in, TimeUnit.MILLISECONDS.convert(quietTime, unit).max(1), time)(effect)
      case TimeoutOp(in, duration, unit, time) =>
        // Cancels its sources but never interrupts a thread blocked in user code (such as
        // Rx.single(Thread.sleep(...))): the interrupt could hit unrelated work on that thread
        val timeoutMillis = TimeUnit.MILLISECONDS.convert(duration, unit).max(1)
        // 0: waiting for the first event, 1: it arrived in time, 2: timed out. Nothing follows the
        // timeout
        val state = AtomicInteger(0)
        // Read by the timer, which may run on another thread
        @volatile
        var inputCancelable = Cancelable.empty
        // The input may block this thread while being subscribed
        val sources = RxRunner.EarlySources(early)
        // Schedule the timeout
        val timeoutCancelable =
          time.scheduleOnce(timeoutMillis) {
            if state.compareAndSet(0, 2) then
              try
                try sources.fire()
                finally inputCancelable.cancel
              finally effect(OnFailure(Rx.TimeoutException(duration, unit)))
          }
        inputCancelable =
          RxRunner(sources, valve, scope).run(in) { ev =>
            // Cancel the timeout on the first event, but continue processing
            if state.compareAndSet(0, 1) then
              timeoutCancelable.cancel
              sources.close()
            if state.get() == 2 then
              RxResult.Stop
            else
              effect(ev)
          }
        // The timeout may fire while subscribing, before inputCancelable is assigned
        if state.get() == 2 then
          inputCancelable.cancel
        Cancelable { () =>
          timeoutCancelable.cancel
          sources.close()
          inputCancelable.cancel
        }
      case z @ ZipOp(r1, r2) =>
        zip(z)(effect)
      case z @ Zip3Op(r1, r2, r3) =>
        zip(z)(effect)
      case z @ Zip4Op(r1, r2, r3, r4) =>
        zip(z)(effect)
      case z @ Zip5Op(r1, r2, r3, r4, r5) =>
        zip(z)(effect)
      case z @ Zip6Op(r1, r2, r3, r4, r5, r6) =>
        zip(z)(effect)
      case z @ Zip7Op(r1, r2, r3, r4, r5, r6, r7) =>
        zip(z)(effect)
      case z @ Zip8Op(r1, r2, r3, r4, r5, r6, r7, r8) =>
        zip(z)(effect)
      case z @ Zip9Op(r1, r2, r3, r4, r5, r6, r7, r8, r9) =>
        zip(z)(effect)
      case z @ Zip10Op(r1, r2, r3, r4, r5, r6, r7, r8, r9, r10) =>
        zip(z)(effect)
      case j @ JoinOp(r1, r2) =>
        join(j)(effect)
      case j @ Join3Op(r1, r2, r3) =>
        join(j)(effect)
      case j @ Join4Op(r1, r2, r3, r4) =>
        join(j)(effect)
      case j @ Join5Op(r1, r2, r3, r4, r5) =>
        join(j)(effect)
      case j @ Join6Op(r1, r2, r3, r4, r5, r6) =>
        join(j)(effect)
      case j @ Join7Op(r1, r2, r3, r4, r5, r6, r7) =>
        join(j)(effect)
      case j @ Join8Op(r1, r2, r3, r4, r5, r6, r7, r8) =>
        join(j)(effect)
      case j @ Join9Op(r1, r2, r3, r4, r5, r6, r7, r8, r9) =>
        join(j)(effect)
      case j @ Join10Op(r1, r2, r3, r4, r5, r6, r7, r8, r9, r10) =>
        join(j)(effect)
      case RxOptionOp(in) =>
        run(in) {
          case e @ OnNext(v) =>
            effect(e)
          case other =>
            effect(other)
        }
      case RxOptionCacheOp(input) =>
        run(input)(effect)
      case NamedOp(input, name) =>
        run(input)(effect)
      case RxStream.StreamOp(input) =>
        run(input)(effect)
      case TryOp(e) =>
        e.eval match
          case Success(x) =>
            // A single-value source: complete after the value, as SingleOp does
            sendOnly(x, effect)
          case Failure(e) =>
            // A failed source ends with OnFailure
            effect(OnFailure(e))
        Cancelable.empty
      case o: RxOptionVar[?] =>
        o.asInstanceOf[RxOptionVar[A]]
          .foreachEvent { ev =>
            effect(ev)
          }
      case c: RxComputed[?] =>
        c.foreachEvent { ev =>
          effect(ev)
        }
      case v: RxVar[?] =>
        v.asInstanceOf[RxVar[A]]
          .foreachEvent { ev =>
            effect(ev)
          }
      case RecoverOp(in, f) =>
        // Set once a recovered failure has ended the stream; later input events are dropped
        val ended = AtomicBoolean(false)
        run(in) { ev =>
          if ended.get() then
            RxResult.Stop
          else
            ev match
              case OnNext(v) =>
                effect(ev)
              case OnError(e) if f.isDefinedAt(e) =>
                Try(effect(OnNext(f(e)))) match
                  case Success(result) =>
                    // Recovery succeeded: pass on the downstream's answer, which is Stop when an
                    // operator after recover failed on the recovered value
                    result
                  case Failure(e2) =>
                    effect(OnError(e2))
              case OnFailure(e) if f.isDefinedAt(e) =>
                // The stream ended with a failure: emit the recovered value, then complete unless
                // the downstream stopped
                ended.set(true)
                Try(effect(OnNext(f(e)))) match
                  case Success(result) =>
                    if result.toContinue then
                      effect(OnCompletion)
                    else
                      result
                  case Failure(e) =>
                    effect(OnFailure(e))
              case other =>
                effect(other)
        }
      case MaterializeOp(in) =>
        // Set at the first error or end: the input may go on after an error
        val ended                        = AtomicBoolean(false)
        def fail(e: Throwable): RxResult =
          ended.set(true)
          Try(effect(OnNext(Result.Failure(e)))) match
            case Success(r) =>
              if r.toContinue then
                effect(OnCompletion)
              else
                r
            case Failure(e2) =>
              // Nothing from the input is sent any more, so complete here
              failOnly(e2, effect)
        run(in) {
          case _ if ended.get() =>
            RxResult.Stop
          case OnNext(v) =>
            effect(OnNext(Result.Success(v)))
          case OnError(e) =>
            fail(e)
          case OnFailure(e) =>
            fail(e)
          case OnCompletion =>
            ended.set(true)
            effect(OnCompletion)
        }
      case RecoverWithOp(in, f) =>
        // Both are read by a recovery stream, which may run on another thread. c2 is assigned after
        // subscribing
        @volatile
        var c1 = Cancelable.empty
        @volatile
        var c2      = Cancelable.empty
        val tracker = NestedStreamTracker()
        // Set when the input has ended, or when a failed recovery stream ended the operator: later
        // input events are not followed
        val inputEnded = AtomicBoolean(false)
        // No event follows the operator's end
        val gate = EndGate(effect)

        def emit(ev: RxEvent): RxResult = gate.emit(ev)

        def dropRecovery(): Unit =
          // Drop it before cancelling: a cancel may make the recovery stream fail or complete, which
          // must not end the operator
          tracker.dropNested()
          c1.cancel
          c1 = Cancelable.empty

        // The operator may have been cancelled while the recovery stream was being subscribed,
        // before c1 was assigned
        def cancelLateRecovery(): Unit =
          if gate.isCancelled then
            c1.cancel

        def endInput(): Unit =
          inputEnded.set(true)
          c2.cancel

        // Recover from an OnError. The input continues past it, so the operator completes once both
        // the input and this recovery stream have ended, and the next input value replaces the
        // recovery stream.
        def recoverError(recoverySource: RxOps[?]): RxResult =
          var toContinue: RxResult = RxResult.Continue
          val current              = tracker.startNested()
          c1 =
            tracker.subscribing(current) {
              held
                .nestedRunner()
                .run(recoverySource) {
                  case ev @ OnNext(_) =>
                    toContinue = emit(ev)
                    toContinue
                  case OnCompletion =>
                    if tracker.endNested(current) then
                      toContinue = emit(OnCompletion)
                    toContinue
                  case ev @ OnError(_) =>
                    toContinue = emit(ev)
                    toContinue
                  case ev @ OnFailure(_) =>
                    // A failed recovery stream ends the operator, unless it was replaced
                    if tracker.isCurrent(current) then
                      endInput()
                      toContinue = emit(ev)
                      toContinue
                    else
                      RxResult.Stop
                }
            }
          cancelLateRecovery()
          toContinue
        end recoverError

        // Recover from an OnFailure, which ended the input: the stream continues as the recovery
        // stream
        def recoverFailure(recoverySource: RxOps[?]): RxResult =
          var toContinue: RxResult = RxResult.Continue
          endInput()
          c1 =
            run(recoverySource) { ev =>
              toContinue = emit(ev)
              toContinue
            }
          cancelLateRecovery()
          toContinue

        lazy val held: HeldInput = HeldInput { ev =>
          if inputEnded.get() || (valve != null && gate.isCancelled) then
            RxResult.Stop
          else
            ev match
              case OnError(e) if f.isDefinedAt(e) =>
                dropRecovery()
                Try(f(e)) match
                  case Success(recoverySource) =>
                    recoverError(recoverySource)
                  case Failure(e2) =>
                    emit(OnError(e2))
              case OnFailure(e) if f.isDefinedAt(e) =>
                dropRecovery()
                Try(f(e)) match
                  case Success(recoverySource) =>
                    recoverFailure(recoverySource)
                  case Failure(e2) =>
                    emit(OnFailure(e2))
              case OnFailure(_) =>
                // Not recovered, so the operator ends here, with any recovery stream
                dropRecovery()
                emit(ev)
              case OnCompletion =>
                // Wait for the recovery stream of an earlier OnError
                inputEnded.set(true)
                tracker.completeInput(emit)
              case OnNext(_) =>
                // The input stays subscribed, and its next value replaces the recovery stream
                dropRecovery()
                emit(ev)
              case OnError(_) =>
                emit(ev)
        }
        c2 = held.subscribe(in)
        // The input may end while subscribing, before c2 is assigned
        if inputEnded.get() then
          c2.cancel
        Cancelable { () =>
          gate.cancel()
          c1.cancel;
          c2.cancel
        }
      case TapOnOp(in, f) =>
        val f0 = f.asInstanceOf[PartialFunction[Try[?], Unit]]
        run(in) { ev =>
          ev match
            case OnNext(v) =>
              Try(f0.applyOrElse(Success(v), (_: Try[?]) => ())) match
                case Success(value) =>
                  effect(ev)
                case Failure(e) =>
                  effect(OnError(e))
            case OnError(e) =>
              Try(f0.applyOrElse(Failure(e), (_: Try[?]) => ())) match
                case Success(value) =>
                  effect(ev)
                case Failure(e2) =>
                  effect(OnError(e2))
            case OnFailure(e) =>
              Try(f0.applyOrElse(Failure(e), (_: Try[?]) => ())) match
                case Success(value) =>
                  effect(ev)
                case Failure(e2) =>
                  effect(OnFailure(e2))
            case _ =>
              effect(ev)
        }
      case OnCancelOp(in, f) =>
        // Set by the first cancel or by an end (OnEnd), so f runs at most once and not after the
        // stream ended
        val ended        = AtomicBoolean(false)
        val subscription =
          run(in) { ev =>
            ev match
              case _: OnEnd =>
                ended.set(true)
              case _ =>
            effect(ev)
          }
        Cancelable { () =>
          try subscription.cancel
          finally
            if ended.compareAndSet(false, true) then
              try
                f()
              catch
                case NonFatal(e) =>
                  warn(s"onCancel failed: ${e.getMessage}", e)
        }
      case BracketOp(acquire, cleanups, body) =>
        BracketRun(
          acquire,
          cleanups.asInstanceOf[Seq[Any => RxOps[?]]],
          body.asInstanceOf[Any => RxOps[?]],
          effect
        ).start()
      case AsyncOp(register, _) =>
        // Deliver at most one result, and none after cancellation
        val done         = AtomicBoolean(false)
        val registration = register { result =>
          if done.compareAndSet(false, true) then
            result match
              case Success(v) =>
                sendOnly(v, effect)
              case Failure(e) =>
                effect(OnFailure(e))
            true
          else
            false
        }
        // Mark as done before unregistering, so a waiter woken in between reports
        // non-delivery and its source can hand back the permit or element
        Cancelable { () =>
          done.set(true)
          registration.cancel
        }
      case MergeOp(sources) =>
        if sources.isEmpty then
          effect(OnCompletion)
          Cancelable.empty
        else
          val fanIn = FanIn(effect)
          // Open every slot first, so a source that completes synchronously cannot end the merge
          val slots = sources.flatMap(_ => fanIn.open())
          sources
            .zip(slots)
            .foreach { (source, slot) =>
              // An earlier source may have stopped the merge synchronously
              if !fanIn.isStopped then
                fanIn.attach(
                  slot,
                  run(source) {
                    case ev @ OnNext(_) =>
                      fanIn.next(ev)
                    case OnCompletion =>
                      fanIn.end(slot)
                    case ev @ OnError(_) =>
                      fanIn.error(slot, ev)
                    case ev @ OnFailure(_) =>
                      fanIn.error(slot, ev)
                  }
                )
            }
          fanIn.cancelable
      case ParFlatMapOp(in, parallelism, f) =>
        val fanIn = FanIn(effect)
        // The fields below are guarded by `pending`
        val pending  = mutable.Queue.empty[Any]
        var active   = 0
        val ready    = mutable.Queue.empty[(fanIn.Slot, Any)]
        var draining = false
        // Closed while every permit is taken. `pending` then holds only the values of sources that
        // can't wait
        val inputValve = RxValve(valve)

        // Hand a finished nested stream's permit to the next pending value, or release it
        def releasePermit(): Unit =
          val next = pending.synchronized {
            if pending.nonEmpty then
              Some(pending.dequeue())
            else
              active -= 1
              inputValve.open()
              None
          }
          next match
            case Some(x) =>
              launch(x)
            case None =>
              inputValve.resume()

        def nextReady(): Option[(fanIn.Slot, Any)] = pending.synchronized {
          if ready.isEmpty then
            draining = false
            None
          else
            Some(ready.dequeue())
        }

        // Open the slot now, so the operator cannot complete before x starts. Nested streams are
        // subscribed from one loop, not recursively: a synchronous nested stream completes inside
        // its subscription and launches the next pending value
        def launch(x: Any): Unit = fanIn
          .open()
          .foreach { slot =>
            val drainHere = pending.synchronized {
              ready.enqueue((slot, x))
              val idle = !draining
              draining = true
              idle
            }
            if drainHere then
              var item = nextReady()
              while item.nonEmpty do
                val (s, v) = item.get
                if !fanIn.isStopped then
                  subscribe(s, v)
                item = nextReady()
          }

        def subscribe(slot: fanIn.Slot, x: Any): Unit =
          Try(f.asInstanceOf[Any => RxOps[?]](x)) match
            case Success(rxb) =>
              fanIn.attach(
                slot,
                run(rxb) {
                  case ev @ OnNext(_) =>
                    fanIn.next(slot, ev, releasePermit)
                  case OnCompletion =>
                    fanIn.end(slot, releasePermit)
                  case ev @ OnError(_) =>
                    fanIn.error(slot, ev, releasePermit, endSlot = true)
                  case ev @ OnFailure(_) =>
                    fanIn.error(slot, ev, releasePermit, endSlot = true)
                }
              )
            case Failure(e) =>
              fanIn.error(slot, OnError(e), releasePermit, endSlot = true)

        fanIn
          .open()
          .foreach { inputSlot =>
            fanIn.attach(
              inputSlot,
              withValve(inputValve).run(in) {
                case OnNext(x) =>
                  val startNow = pending.synchronized {
                    if active < parallelism then
                      active += 1
                      if active == parallelism then
                        inputValve.close()
                      true
                    else
                      pending.enqueue(x)
                      false
                  }
                  if startNow then
                    launch(x)
                  fanIn.result
                case OnCompletion =>
                  fanIn.end(inputSlot)
                case ev @ OnError(_) =>
                  fanIn.error(inputSlot, ev)
                case ev @ OnFailure(_) =>
                  fanIn.error(inputSlot, ev)
              }
            )
          }
        fanIn.cancelable
      case SingleOp(v) =>
        Try(v.eval) match
          case Success(x) =>
            sendOnly(x, effect)
          case Failure(e) =>
            // A failed source ends with OnFailure
            effect(OnFailure(e))
        Cancelable.empty
      case SeqOp(inputList) =>
        // Emit the list until the downstream stops or the subscription is cancelled
        val cancelled = AtomicBoolean(false)
        @tailrec
        def loop(lst: List[A]): Unit =
          if !cancelled.get then
            lst match
              case Nil =>
                effect(OnCompletion)
              case head :: tail =>
                if !paused(() => resume(lst)) && effect(OnNext(head)).toContinue then
                  loop(tail)
        def resume(lst: List[A]): Unit = loop(lst)
        val subscription               = Cancelable(() => cancelled.set(true))
        // A timeout must be able to stop the loop before this returns
        if early != null then
          early.add(subscription)
        try
          Try(inputList.eval.toList) match
            case Success(lst) =>
              loop(lst)
            case Failure(e) =>
              // A failed source ends with OnFailure
              effect(OnFailure(e))
        finally
          if early != null then
            early.remove(subscription)
        subscription
      case IteratorOp(open) =>
        iterate(open)(effect)
      case source: RxSource[?] =>
        val cancelled = AtomicBoolean(false)
        // Set by OnCompletion, or by a downstream Stop: nothing more is read
        val ended = AtomicBoolean(false)
        // True from calling source.next until its event arrives
        val awaiting = AtomicBoolean(false)
        val current  = AtomicReference[Cancelable](Cancelable.empty)

        def active: Boolean = !cancelled.get && !ended.get

        def finish(): Unit =
          ended.set(true)
          if early != null then
            early.remove(subscription)

        def deliver(ev: RxEvent): RxResult =
          awaiting.set(false)
          if cancelled.get || ended.get then
            RxResult.Stop
          else
            ev match
              case end: OnEnd =>
                finish()
                effect(end)
              case other =>
                val r =
                  other match
                    case OnNext(v) =>
                      effect(OnNext(v.asInstanceOf[A]))
                    case _ =>
                      effect(other)
                if !r.toContinue then
                  finish()
                  source.abandon()
                r

        // False if a cancel came before this read. A cancel that comes later wakes the read
        def startAwaiting(): Boolean =
          awaiting.set(true)
          !cancelled.get || !awaiting.compareAndSet(true, false)

        // Call cancelNext once per read that waits
        def wakeNext(): Unit =
          if awaiting.compareAndSet(true, false) then
            source.cancelNext()

        // Read one event at a time. An event that is already available continues this loop; one
        // that arrives later continues from its callback. Polling `next` again before its event
        // arrives would spin on an empty source.
        def pull(): Unit =
          var again = true
          while again && active && !paused(() => pull()) && startAwaiting() do
            // 0: waiting, 1: the event arrived during run(next), 2: run(next) returned first
            val state = AtomicInteger(0)
            current.set(
              run(source.nextUnless(() => cancelled.get)) {
                case OnNext(ev: RxEvent) =>
                  deliver(ev)
                case ev @ OnError(_) =>
                  // The effect threw. The end of `next` follows, and then reading continues
                  deliver(ev)
                case other =>
                  // The event's Rx ended
                  val r =
                    other match
                      case end: OnFailure =>
                        deliver(end)
                      case _ =>
                        RxResult.Continue
                  if !state.compareAndSet(0, 1) then
                    pull()
                  r
              }
            )
            // A cancellation that ran before this subscription existed could not cancel it
            if cancelled.get then
              current.get.cancel
              wakeNext()
            again = !state.compareAndSet(0, 2)
        end pull

        lazy val subscription: Cancelable = Cancelable { () =>
          if cancelled.compareAndSet(false, true) then
            if early != null then
              early.remove(subscription)
            current.get.cancel
            wakeNext()
        }
        // pull may block this thread, so a timeout must know the subscription before it
        if early != null then
          early.add(subscription)
        pull()
        subscription

  /** One subscription to a `bracket` */
  private class BracketRun(
      acquire: RxOps[?],
      cleanups: Seq[Any => RxOps[?]],
      body: Any => RxOps[?],
      effect: RxEvent => RxResult
  ):
    private val releaseScope = RxRunner.ReleaseScope()
    private val acquiring    = RxRunner.LateCancelable()
    private val using        = RxRunner.LateCancelable()
    private val acquired     = AtomicReference[Option[Any]](None)
    @volatile
    private var cancelled = false

    // The downstream wants no more values
    @volatile
    private var stopped = false

    @volatile
    private var bodyEnded = false

    // The source of `acquire` may block while it is being subscribed, and still return a resource
    @volatile
    private var acquireSubscribed = false

    // Whether the outer scope is held, and whether the body's subscription holds this one
    private val holdsOuter   = AtomicBoolean(scope != null)
    private val holdsForBody = AtomicBoolean(false)
    // Thrown by the downstream through a source of the body
    private var thrown: Throwable = null
    // The last error sent to the downstream, which may throw it back
    private var reported: Throwable = null
    // The fields below are guarded by this
    private var isReleased        = false
    private var pendingEnd: OnEnd = null

    def start(): Cancelable =
      if scope != null then
        scope.hold()
      try
        acquiring.set(runner.run(acquire)(onAcquire(_)))
      finally
        acquireSubscribed = true
        leaveIfCancelled()
      Cancelable { () =>
        cancelled = true
        try
          try acquiring.cancel
          finally using.cancel
        finally
          release()
          leaveIfCancelled()
      }

    /** There is nothing to release any more */
    private def leaveOuter(): Unit =
      if holdsOuter.compareAndSet(true, false) then
        scope.unhold()

    private def leaveIfCancelled(): Unit =
      if cancelled && acquireSubscribed && acquired.get().isEmpty then
        leaveOuter()

    private def onAcquire(ev: RxEvent): RxResult =
      ev match
        case OnNext(a) =>
          if acquired.compareAndSet(None, Some(a)) then
            use(a)
          RxResult.Stop
        case OnError(e) if thrown != null && (e eq thrown) =>
          // The source of `acquire` caught what the downstream threw
          throw e
        case _ if cancelled || acquired.get().isDefined =>
          RxResult.Stop
        case end: OnEnd =>
          leaveOuter()
          effect(end)
        case other =>
          val r = effect(other)
          if !r.toContinue then
            stopped = true
          r

    private def use(a: Any): Unit =
      if cancelled || stopped then
        release()
      else
        releaseScope.hold()
        holdsForBody.set(true)
        try
          using.set {
            val rx =
              try
                body(a)
              catch
                case NonFatal(e) =>
                  Rx.exception(e)
            RxRunner(early, valve, releaseScope).run(rx)(receive(_))
          }
        catch
          case NonFatal(e) =>
            thrown = e
            // The source of the body ended with this exception. Throw it to the caller if it came
            // from handling an error or the end
            if e eq reported then
              receive(OnCompletion)
              throw e
            else
              try receive(OnError(e))
              finally receive(OnCompletion)
        finally
          bodySubscribed()

    private def bodySubscribed(): Unit =
      if holdsForBody.compareAndSet(true, false) then
        releaseScope.unhold()

    private def receive(ev: RxEvent): RxResult =
      ev match
        case _ if cancelled || bodyEnded =>
          RxResult.Stop
        case end: OnEnd =>
          bodyEnded = true
          // The body may end while its source still blocks the subscribing thread, as in a timeout
          bodySubscribed()
          finish(end)
          RxResult.Stop
        case _ if stopped =>
          RxResult.Stop
        case other =>
          other match
            case OnError(e) =>
              reported = e
            case _ =>
          val r = effect(other)
          if !r.toContinue then
            stopped = true
            // Also ends the nested streams that the event didn't come from
            try using.cancel
            finally release()
          r

    private def finish(end: OnEnd): Unit =
      val endNow = synchronized {
        if !isReleased then
          pendingEnd = end
        isReleased
      }
      if endNow then
        sendEnd(end, Nil)
      else
        release()

    /** Does nothing if there is nothing to release, or after the first call */
    private def release(): Unit = acquired
      .get()
      .foreach { a =>
        releaseScope.release(() => cleanup(a, cleanups.toList, Nil))
      }

    private def cleanup(a: Any, rest: List[Any => RxOps[?]], errors: List[Throwable]): Unit =
      rest match
        case Nil =>
          val end = synchronized {
            isReleased = true
            pendingEnd
          }
          leaveOuter()
          sendEnd(end, errors.reverse)
        case f :: tail =>
          val ended                                = AtomicBoolean(false)
          def next(error: Option[Throwable]): Unit =
            if ended.compareAndSet(false, true) then
              cleanup(a, tail, error.toList ++ errors)
          try
            // Not this runner: a timeout or a closed valve must not stop a cleanup
            RxRunner
              .runner
              .run(f(a)) {
                case OnNext(_) =>
                  RxResult.Continue
                case OnError(e) =>
                  next(Some(e))
                  RxResult.Stop
                case OnFailure(e) =>
                  next(Some(e))
                  RxResult.Stop
                case OnCompletion =>
                  next(None)
                  RxResult.Stop
              }
          catch
            case NonFatal(e) if !ended.get() =>
              next(Some(e))

    /** Without an end to send, the downstream has stopped or cancelled */
    private def sendEnd(last: OnEnd, errors: List[Throwable]): Unit =
      if last == null || cancelled then
        errors.foreach(RxRunner.reportUnhandled(_))
      else
        val allErrors =
          last match
            case OnFailure(e) =>
              e :: errors
            case _ =>
              errors
        allErrors match
          case Nil =>
            effect(OnCompletion)
          case e :: others =>
            reported = ExceptionUtil.combineErrors(e, others)
            effect(OnFailure(reported))

  end BracketRun

  /**
    * Read an iterator one element at a time, until it ends, the downstream stops, or the
    * subscription is cancelled.
    */
  private def iterate(open: () => (Iterator[Any], () => Unit))(
      effect: RxEvent => RxResult
  ): Cancelable = IteratorRun(open, effect).start()

  /**
    * One subscription to an iterator. The thread that reads also closes, so a close never overlaps
    * a read. While the valve holds it back no thread reads, and a cancel closes it.
    */
  private class IteratorRun(open: () => (Iterator[Any], () => Unit), effect: RxEvent => RxResult):
    import IteratorRun.*

    private val state = AtomicInteger(Reading)
    @volatile
    private var cancelled = false

    // Used by the thread that reads, or by the one that cancels while it is paused
    private var it: Iterator[Any] = null
    private var close: () => Unit = () => ()

    private val subscription: Cancelable = Cancelable { () =>
      cancelled = true
      if state.compareAndSet(Paused, Ended) then
        end(null)
    }

    def start(): Cancelable =
      if scope != null then
        scope.hold()
      if early != null then
        early.add(subscription)
      read()
      subscription

    private def resume(): Unit =
      if state.compareAndSet(Paused, Reading) then
        read()

    private def next(): RxEvent =
      Try {
        if it == null then
          val (iterator, closeIt) = open()
          it = iterator
          close = closeIt
        if it.hasNext then
          OnNext(it.next())
        else
          OnCompletion
      } match
        case Success(ev) =>
          ev
        case Failure(e) =>
          // A failed source ends with OnFailure
          OnFailure(e)

    private def read(): Unit =
      var last: OnEnd = null
      // Another thread may read or close the iterator
      var released = false

      def pause(): Unit =
        state.set(Paused)
        // The state comes first, since another thread may resume at once. A cancel that came before
        // it leaves the close to this thread, and one that comes after it closes the iterator
        released =
          (!cancelled && valve.await(() => resume())) || !state.compareAndSet(Paused, Reading)

      try RxRunner.onDemand {
          var stopped = false
          while last == null && !stopped && !cancelled && !released do
            if valve != null then
              pause()
            if !released && !cancelled then
              next() match
                case e: OnEnd =>
                  last = e
                case ev =>
                  if !cancelled then
                    stopped = !effect(ev).toContinue
        }
      finally
        if !released then
          end(last)

    end read

    private def end(ev: OnEnd): Unit =
      var last = ev
      try
        try
          close()
        catch
          case NonFatal(e) =>
            last match
              case OnFailure(cause) =>
                ExceptionUtil.combineErrors(cause, List(e))
              case null =>
                // Stopped or cancelled: the downstream wants no more events
                RxRunner.reportUnhandled(e)
              case _ =>
                last = OnFailure(e)
        finally
          if scope != null then
            scope.unhold()
        if last != null && !cancelled then
          effect(last)
      finally
        if early != null then
          early.remove(subscription)

  end IteratorRun

  private object IteratorRun:
    final val Reading = 0
    final val Paused  = 1
    final val Ended   = 2

  /**
    * Send the value of a source that has only one, then complete. If the downstream throws on the
    * value, it gets the error before the completion: the source has sent everything it had.
    */
  private def sendOnly(v: Any, effect: RxEvent => RxResult): RxResult =
    Try(effect(OnNext(v))) match
      case Success(_) =>
        effect(OnCompletion)
      case Failure(e) =>
        failOnly(e, effect)

  private def failOnly(e: Throwable, effect: RxEvent => RxResult): RxResult =
    // Complete also when the downstream throws on the error
    var result: RxResult = RxResult.Stop
    try effect(OnError(e))
    finally result = effect(OnCompletion)
    result

  /**
    * A base implementation for merging streams and generating tuples. The inputs may emit from
    * different threads: one thread at a time owns the delivery, and events of other threads wait in
    * a queue that the owner drains. The owner chooses what to send for an event under the lock, and
    * sends it outside the lock before it takes the next one, so a newer combination never overtakes
    * an older one. Unlike `FanIn`, a downstream `Stop` does not close this operator.
    *
    * @param input
    * @tparam A
    */
  private abstract class CombinedStream[A](input: Rx[A], effect: RxEvent => RxResult)
      extends OwnerDelivery
      with LogSupport:
    override protected type Q = JoinQueued

    protected val size = input.parents.size

    // The fields below, and those of subclasses, are guarded by this
    protected val lastEvent: Array[RxEvent] = Array.fill(size)(null)
    private val c: Array[Cancelable]        = Array.fill(size)(Cancelable.empty)
    // The downstream answered Stop to a queued event of the input: its next event answers it
    private val stopOwed: Array[Boolean] = Array.fill(size)(false)
    // A terminal event was chosen: nothing can follow it
    private var completed = false
    // A failure was accepted and waits for delivery: nothing more is accepted
    private var failing   = false
    private var cancelled = false
    // A cancel dropped an event. Sending later ones would leave a gap, so they are dropped, too
    private var closed = false
    // An event of another thread ended or closed this operator, or a failure of one waits. A source
    // can't report an exception of the downstream from then on
    private var overtaken = false

    // Called under the lock
    protected def nextValue: Option[Seq[Any]]

    // Called under the lock
    protected def update(index: Int, v: A): Unit

    // Called under the lock
    protected def isCompleted: Boolean

    def run(): Cancelable =
      for i <- 0 until size do
        val subscription = runner.run(input.parents(i))(e => receive(i, e))
        synchronized {
          c(i) = subscription
        }
      receive(JoinAllSubscribed, null)
      Cancelable { () =>
        val subscriptions = synchronized {
          cancelled = true
          if queue.nonEmpty then
            close()
            queue.clear()
          c.toList
        }
        subscriptions.foreach(_.cancel)
      }

    /**
      * Process an event now, or leave it to the thread that is delivering. A re-entrant event is
      * processed before this returns, after the events queued before it. A queued event answers
      * Continue, since the downstream has not answered yet.
      */
    private def receive(index: Int, ev: RxEvent): RxResult =
      trace(s"c(${index}) ${ev}")
      val me                 = Thread.currentThread()
      var chosen: JoinOutput = null
      var outermost          = false
      var queued: JoinQueued = null
      var owed               = false
      var accepted           = false
      synchronized {
        if !completed && !failing && !closed then
          outermost = owner == null
          val mine = outermost || (owner eq me)
          if cancelled && !mine then
            // Nothing may wait after a cancel
            close()
          else
            accepted = true
            if index >= 0 then
              owed = stopOwed(index)
              stopOwed(index) = false
            if mine && (outermost || queue.isEmpty) then
              owner = me
              chosen = choose(index, ev)
            else
              queued = JoinQueued(index, ev)
              queued.reentrant = mine
              queue.enqueue(queued)
              failing = ev.isInstanceOf[OnFailure]
              if failing && !mine then
                overtaken = true
      }
      val r =
        if !accepted then
          RxResult.Stop
        else if outermost then
          sendAndRelease(chosen)
        else if chosen != null then
          unlessOvertaken(send(chosen))
        else if queued.reentrant then
          unlessOvertaken(drainUpTo(queued))
        else if ev.isInstanceOf[OnFailure] then
          RxResult.Stop
        else
          RxResult.Continue
      if owed then
        RxResult.Stop
      else
        r

    end receive

    /**
      * Record an event, and choose what to send for it. Called under the lock by the owner
      */
    private def choose(index: Int, ev: RxEvent): JoinOutput =
      if index >= 0 then
        lastEvent(index) = ev
      ev match
        case OnNext(v) =>
          update(index, v.asInstanceOf[A])
        case _ =>
      if lastEvent.exists(isError) then
        // A source that ended with a failure ends this operator with a failure, too. An OnError is
        // reported each time, as each source goes on after it
        val failed = lastEvent.exists(_.isInstanceOf[OnFailure])
        if failed then
          completed = true
        JoinOutput.Errors(
          lastEvent
            .toList
            .collect {
              case OnError(e) =>
                e
              case OnFailure(e) =>
                e
            },
          failed
        )
      else
        val values =
          ev match
            case _: OnNext =>
              nextValue
            case _ =>
              None
        values match
          case Some(v) =>
            JoinOutput.Values(v)
          case None =>
            if complete() then
              JoinOutput.Completion
            else
              JoinOutput.Nothing
      end if

    end choose

    // Called under the lock by the owner. True if the caller must send OnCompletion
    private def complete(): Boolean =
      val done = !completed && !closed && isCompleted
      if done then
        completed = true
      done

    // Called under the lock
    private def close(): Unit =
      closed = true
      overtaken = true

    // Report an exception of the downstream here, if the source can't do it any more
    private def unlessOvertaken(body: => RxResult): RxResult =
      try
        body
      catch
        case NonFatal(e) if synchronized(overtaken) =>
          RxRunner.reportUnhandled(e)
          RxResult.Stop

    // Send what the owner chose, outside the lock
    private def sendChosen(chosen: JoinOutput): RxResult =
      chosen match
        case JoinOutput.Nothing =>
          RxResult.Continue
        case JoinOutput.Completion =>
          effect(OnCompletion)
        case JoinOutput.Values(values) =>
          effect(OnNext(toTuple(values)))
        case JoinOutput.Errors(errors, failed) =>
          // If there are multiple exceptions, add them to the suppressed list
          val ex = ExceptionUtil.combineErrors(errors.head, errors.tail)
          if failed then
            effect(OnFailure(ex))
          else
            effect(OnError(ex))

    private def send(chosen: JoinOutput): RxResult =
      val r = sendChosen(chosen)
      // Emitting can complete zip: its shortest source has completed and its last buffered value
      // has just been paired
      if r.toContinue && chosen.isValue && synchronized(complete()) then
        effect(OnCompletion)
      else
        r

    // Send as `send`, as the outermost delivery of the owner
    private def sendAndRelease(chosen: JoinOutput): RxResult =
      var r: RxResult       = RxResult.Stop
      var thrown: Throwable = null
      var released          = false
      try
        r = sendChosen(chosen)
        // One locked step for the completion and the release
        val done = synchronized {
          val done = r.toContinue && chosen.isValue && complete()
          if !done && queue.isEmpty then
            owner = null
            released = true
          done
        }
        if done then
          r = effect(OnCompletion)
      catch
        case e: Throwable =>
          thrown = e
      if !released then
        try
          drainAndRelease()
        catch
          case e: Throwable =>
            if thrown != null && (thrown ne e) then
              e.addSuppressed(thrown)
            throw e
      if thrown == null then
        r
      else
        unlessOvertaken(throw thrown)

    end sendAndRelease

    // Process an event that the owner took from the queue
    override protected def sendOwn(q: JoinQueued): RxResult =
      val chosen = synchronized {
        // A cancel may have come after the event was taken
        if cancelled && !q.reentrant then
          close()
        if completed || closed then
          null
        else
          choose(q.index, q.ev)
      }
      if chosen == null then
        RxResult.Stop
      else
        send(chosen)

    /**
      * Process an event of another thread. An exception of the downstream must not reach the source
      * that this thread is running, so a value's exception becomes an OnError, as sources do, and
      * others are reported. The OnError is not recorded as the input's last event, so later values
      * still pair.
      */
    override protected def sendOfOtherThread(q: JoinQueued): Unit =
      var r: RxResult = RxResult.Continue
      reportFailure {
        try
          r = sendOwn(q)
        catch
          case NonFatal(e)
              if q.ev.isInstanceOf[OnNext] && !synchronized(completed || closed || cancelled) =>
            r = effect(OnError(e))
            if r.toContinue && synchronized(complete()) then
              r = effect(OnCompletion)
      }
      synchronized {
        if completed then
          overtaken = true
        else if !r.toContinue && q.index >= 0 && !q.ev.isInstanceOf[OnEnd] then
          stopOwed(q.index) = true
      }

    // This code is a bit ad-hoc because there is no way to produce tuples from Seq[X]
    private def toTuple(values: Seq[Any]): A =
      val tuple =
        values.size match
          case 2 =>
            (values(0), values(1))
          case 3 =>
            (values(0), values(1), values(2))
          case 4 =>
            (values(0), values(1), values(2), values(3))
          case 5 =>
            (values(0), values(1), values(2), values(3), values(4))
          case 6 =>
            (values(0), values(1), values(2), values(3), values(4), values(5))
          case 7 =>
            (values(0), values(1), values(2), values(3), values(4), values(5), values(6))
          case 8 =>
            (values(0), values(1), values(2), values(3), values(4), values(5), values(6), values(7))
          case 9 =>
            (
              values(0),
              values(1),
              values(2),
              values(3),
              values(4),
              values(5),
              values(6),
              values(7),
              values(8)
            )
          case 10 =>
            (
              values(0),
              values(1),
              values(2),
              values(3),
              values(4),
              values(5),
              values(6),
              values(7),
              values(8),
              values(9)
            )
          case other =>
            throw new NotImplementedError(
              s"combining 10+ more Rx operators is not yet supported: ${other}"
            )
      tuple.asInstanceOf[A]

    end toTuple

  end CombinedStream

  private class ZipStream[A](input: Rx[A], effect: RxEvent => RxResult)
      extends CombinedStream[A](input, effect):
    private val lastValueBuffer: Array[Queue[A]] = Array.fill(size)(Queue.empty[A])

    override protected def nextValue: Option[Seq[Any]] =
      if lastValueBuffer.forall(_.nonEmpty) then
        val values =
          for i <- 0 until lastValueBuffer.size
          yield
            val (v, newQueue) = lastValueBuffer(i).dequeue
            lastValueBuffer(i) = newQueue
            v
        Some(values)
      else
        None

    override protected def update(index: Int, v: A): Unit =
      lastValueBuffer(index) = lastValueBuffer(index).enqueue(v)

    // Complete once a completed source has no buffered value left to pair (the shortest source
    // ends zip). Values must not count: an RxVar delivers its current value on subscription.
    override protected def isCompleted: Boolean = (0 until size).exists(i =>
      (lastEvent(i) eq OnCompletion) && lastValueBuffer(i).isEmpty
    )

  /**
    * Holds the latest value of an input until a timer emits it. Values from the timer and events
    * from the input may come on different threads, or while the subscriber is receiving a value:
    * queued events are delivered one at a time in order, so an end never overtakes a value.
    *
    * @param periodic
    *   true if one timer serves every value. Otherwise a timer is armed per value, and is cancelled
    *   when the value is taken
    */
  private class HeldValueEmitter(effect: RxEvent => RxResult, periodic: Boolean = false):
    // Guards the fields below. `effect` is called outside the lock
    private val lock                = Object()
    private var latest: Option[Any] = None
    private var timer               = Cancelable.empty
    // A timer waits to emit the held value
    private var armed = false
    private var input = Cancelable.empty
    // Events waiting for delivery
    private var queue = Queue.empty[RxEvent]
    // A thread is delivering the queued events
    private var emitting = false
    // The input ended, the downstream stopped, or the subscription was cancelled
    private var finished = false

    /**
      * Hold the value in place of the previous one. `arm` takes whether a timer is already waiting.
      */
    def hold(v: Any)(arm: Boolean => Unit): RxResult = lock.synchronized {
      if finished then
        RxResult.Stop
      else
        latest = Some(v)
        arm(armed)
        RxResult.Continue
    }

    /**
      * Replace the timer
      */
    def setTimer(newTimer: => Cancelable): Unit = lock.synchronized {
      timer.cancel
      timer = newTimer
      // A timer that fires at once has already taken the value
      armed = latest.isDefined
    }

    /**
      * Emit the held value, if `isCurrent` holds. Called from the timer.
      */
    def emitHeld(isCurrent: => Boolean = true): Unit =
      val start = lock.synchronized {
        if !finished && isCurrent && latest.isDefined then
          enqueueHeld()
          startDelivery()
        else
          false
      }
      if start then
        deliverAll()

    /**
      * Emit the held value, then the event. `OnEnd` finishes this emitter. If a value is being
      * emitted, the events follow it.
      */
    def flush(ev: RxEvent): RxResult =
      val (accepted, start) = lock.synchronized {
        if finished then
          (false, false)
        else
          enqueueHeld()
          queue = queue.enqueue(ev)
          if ev.isInstanceOf[OnEnd] then
            finished = true
            timer.cancel
          (true, startDelivery())
      }
      if start then
        deliverAll()
      else if accepted && !ev.isInstanceOf[OnEnd] then
        RxResult.Continue
      else
        RxResult.Stop

    /**
      * Emit the event at once, leaving the held value
      */
    def pass(ev: RxEvent): RxResult =
      if lock.synchronized(finished) then
        RxResult.Stop
      else
        val r = effect(ev)
        if !r.toContinue then
          cancel()
        r

    /**
      * Run the input, and return the subscription to this emitter
      */
    def subscribe(runInput: => Cancelable): Cancelable =
      val subscription = runInput
      // The downstream may have stopped while the input was being subscribed
      val stopped = lock.synchronized {
        input = subscription
        finished
      }
      if stopped then
        subscription.cancel
      Cancelable(() => cancel())

    // Drop the value and the events still waiting, and unsubscribe from the input
    private def cancel(): Unit =
      val subscription = lock.synchronized {
        finished = true
        latest = None
        queue = Queue.empty
        timer.cancel
        input
      }
      subscription.cancel

    private def enqueueHeld(): Unit =
      latest.foreach(x => queue = queue.enqueue(OnNext(x)))
      latest = None
      if !periodic then
        timer.cancel
        armed = false

    // True if the caller must deliver the queue. Otherwise the running delivery takes the events
    private def startDelivery(): Boolean =
      val idle = !emitting
      emitting = true
      idle

    private def deliverAll(): RxResult =
      var result: RxResult   = RxResult.Continue
      var failure: Throwable = null
      var next               = dequeue()
      while next.isDefined do
        try
          result = effect(next.get)
          // After an end, there is nothing left to stop
          if !result.toContinue && !next.get.isInstanceOf[OnEnd] then
            cancel()
        catch
          case e: Throwable =>
            // Deliver the rest first, so that a queued end isn't lost
            if failure == null then
              failure = e
            else if failure ne e then
              failure.addSuppressed(e)
        next = dequeue()
      if failure != null then
        throw failure
      result

    // One lock covers the empty check and the end of the delivery, so no event gets in between
    private def dequeue(): Option[RxEvent] = lock.synchronized {
      if queue.isEmpty then
        emitting = false
        None
      else
        val (ev, rest) = queue.dequeue
        queue = rest
        Some(ev)
    }

  end HeldValueEmitter

  /**
    * Hold the latest input value and emit it at the end of each time window. The end of the input
    * flushes the held value first.
    */
  private def throttleLast[A](in: RxOps[A], windowMillis: Long, time: RxTimeProvider)(
      effect: RxEvent => RxResult
  ): Cancelable =
    val emitter = HeldValueEmitter(effect, periodic = true)
    emitter.setTimer(time.schedulePeriodically(windowMillis, windowMillis)(emitter.emitHeld()))
    emitter.subscribe {
      run(in) {
        case OnNext(v) =>
          emitter.hold(v)(_ => ())
        case end: OnEnd =>
          emitter.flush(end)
        case other =>
          emitter.pass(other)
      }
    }

  /**
    * Hold the latest input value and emit it once no value came for `quietMillis`. The end of the
    * input flushes the held value first.
    */
  private def debounce[A](in: RxOps[A], quietMillis: Long, time: RxTimeProvider)(
      effect: RxEvent => RxResult
  ): Cancelable =
    val emitter = HeldValueEmitter(effect)
    // Tells the current timer from a replaced one that was already running when it was cancelled
    var generation = 0L
    emitter.subscribe {
      run(in) {
        case OnNext(v) =>
          emitter.hold(v) { _ =>
            generation += 1
            val scheduled = generation
            emitter.setTimer(
              time.scheduleOnce(quietMillis)(emitter.emitHeld(scheduled == generation))
            )
          }
        case end: OnEnd =>
          emitter.flush(end)
        case other =>
          emitter.pass(other)
      }
    }

  /**
    * Hold the latest input value and emit it on the next frame. A terminal event or an error
    * flushes the held value first. An end (OnCompletion or OnFailure) ends the operator.
    */
  private def sampleFrame[A](in: RxOps[A], frames: RxFrameProvider)(
      effect: RxEvent => RxResult
  ): Cancelable =
    val emitter = HeldValueEmitter(effect)
    emitter.subscribe {
      run(in) {
        case OnNext(v) =>
          emitter.hold(v) { armed =>
            if !armed then
              emitter.setTimer(frames.requestFrame(emitter.emitHeld()))
          }
        case other =>
          emitter.flush(other)
      }
    }

  private def zip[A](input: Rx[A])(effect: RxEvent => RxResult): Cancelable = ZipStream(
    input,
    effect
  ).run()

  private class JoinStream[A](input: Rx[A], effect: RxEvent => RxResult)
      extends CombinedStream[A](input, effect):
    private val lastValue: Array[Option[A]] = Array.fill(size)(None)

    override protected def nextValue: Option[Seq[Any]] =
      if lastValue.forall(_.nonEmpty) then
        val values =
          for i <- 0 until lastValue.size
          yield lastValue(i).get
        Some(values)
      else
        None

    override protected def update(index: Int, v: A): Unit = lastValue(index) = Some(v)

    override protected def isCompleted: Boolean = lastEvent.forall(_ eq OnCompletion)

  private def join[A](input: Rx[A])(effect: RxEvent => RxResult): Cancelable = JoinStream(
    input,
    effect
  ).run()

  /**
    * Tracks an input stream and its current nested stream (flatMap, transformRx), so that the
    * operator completes only after both terminate: an asynchronous nested stream (e.g., Rx.future)
    * must not be cut off by the input's completion. The two may terminate on different threads, so
    * the state is guarded by a lock.
    */
  private class NestedStreamTracker:
    private var inputDone    = false
    private var nestedActive = false
    // Identifies the current nested stream, so a replaced (cancelled) one cannot end it
    private var generation = 0

    /**
      * Register a new nested stream and return its generation
      */
    def startNested(): Int = synchronized {
      generation += 1
      nestedActive = true
      generation
    }

    /**
      * The current nested stream was cancelled without a replacement (the function building the
      * next one threw), so the input's completion no longer waits for it
      */
    def dropNested(): Unit = synchronized {
      generation += 1
      nestedActive = false
    }

    /**
      * The current nested stream is being replaced: it cannot end any more, and the input's
      * completion waits for the next one
      */
    def replaceNested(): Unit = synchronized {
      generation += 1
    }

    /**
      * True unless the nested stream `current` was replaced or dropped
      */
    def isCurrent(current: Int): Boolean = synchronized {
      current == generation
    }

    /**
      * Mark the nested stream `current` as terminated; true if the input has already completed and
      * the nested stream had not ended before
      */
    def endNested(current: Int): Boolean = synchronized {
      if current == generation && nestedActive then
        nestedActive = false
        inputDone
      else
        false
    }

    /**
      * Subscribe to the nested stream `current`. If the subscription throws (e.g., the downstream
      * threw on a value of `Rx.fromSeq`), no end will follow, so the input does not wait for it
      */
    def subscribing(current: Int)(subscribe: => Cancelable): Cancelable =
      try
        subscribe
      catch
        case e: Throwable =>
          synchronized {
            if current == generation then
              nestedActive = false
          }
          throw e

    /**
      * Mark the input as completed. Report the completion now unless the nested stream is still
      * active, in which case it is reported when the nested stream terminates. A repeated call is
      * ignored: a source may report OnCompletion after an OnError that transformRx already treated
      * as the input's end.
      */
    def completeInput(effect: RxEvent => RxResult): RxResult =
      val (alreadyDone, waitForNested) = synchronized {
        val done = inputDone
        inputDone = true
        (done, nestedActive)
      }
      if alreadyDone then
        RxResult.Stop
      else if waitForNested then
        RxResult.Continue
      else
        effect(OnCompletion)

  end NestedStreamTracker

  /**
    * Orders the end of an operator whose events may come from several threads: nothing follows it,
    * and it waits for the values and errors that other threads are delivering. Only an end waits.
    * The downstream is called outside the lock, and an end raised within a delivery of the same
    * thread is sent at once, so no thread waits for itself.
    */
  private class EndGate(effect: RxEvent => RxResult):
    @volatile
    private var ended = false

    // Thrown by the downstream on the end
    @volatile
    private var thrownOnEnd: Throwable = null

    // The fields below are guarded by this. The end that waits for other threads
    private var waiting: OnEnd = null
    private var cancelled      = false
    // One entry per delivery in progress
    private var delivering: List[Thread] = Nil

    /** True once an end was accepted, even if it has not been delivered yet */
    def isEnded: Boolean = ended

    def isCancelled: Boolean = synchronized(cancelled)

    def emit(ev: RxEvent): RxResult =
      ev match
        case e: OnEnd =>
          end(e)(())
        case _ =>
          val me       = Thread.currentThread()
          val accepted = synchronized {
            if !ended then
              delivering = me :: delivering
            !ended
          }
          if accepted then
            deliver(ev, me)
          else
            RxResult.Stop

    /**
      * End the operator, unless it has ended. `cleanup` cancels its streams: whatever they send
      * from there is dropped
      */
    def end(ev: OnEnd)(cleanup: => Unit): RxResult =
      val first = synchronized {
        val first = !ended
        ended = true
        first
      }
      if !first then
        RxResult.Stop
      else
        var result: RxResult = RxResult.Stop
        try
          cleanup
        finally
          val now = synchronized {
            val now = delivering.forall(_ eq Thread.currentThread())
            if !now && !cancelled then
              waiting = ev
            now
          }
          if now then
            try
              result = effect(ev)
            catch
              case NonFatal(e) =>
                thrownOnEnd = e
                throw e
        result

    /**
      * True if the event is an exception of the downstream on the end, which a source caught and
      * sends back. It cannot be delivered, so it is reported here
      */
    def isThrownOnEnd(ev: RxEvent): Boolean =
      ev match
        case OnError(e) if e eq thrownOnEnd =>
          thrownOnEnd = null
          RxRunner.reportUnhandled(e)
          true
        case _ =>
          false

    /**
      * Drop the end that waits. A downstream Stop does not: `concat` needs the end for its cleanup
      */
    def cancel(): Unit = synchronized {
      cancelled = true
      waiting = null
    }

    private def deliver(ev: RxEvent, me: Thread): RxResult =
      var result: RxResult  = RxResult.Stop
      var thrown: Throwable = null
      try
        result = effect(ev)
      catch
        case e: Throwable =>
          thrown = e
      val endNow = synchronized {
        delivering = remove(delivering, me)
        if delivering.isEmpty then
          val e = waiting
          waiting = null
          e
        else
          null
      }
      if endNow != null then
        // It belongs to another source, so its exception must not reach this one
        try
          result = effect(endNow)
        catch
          case NonFatal(e) =>
            RxRunner.reportUnhandled(e)
      thrown match
        case null =>
          result
        case NonFatal(e) if ended =>
          // The source can't report it downstream any more: nothing follows the end
          RxRunner.reportUnhandled(e)
          RxResult.Stop
        case e =>
          throw e

    end deliver

    private def remove(threads: List[Thread], t: Thread): List[Thread] =
      if threads.head eq t then
        threads.tail
      else
        threads.head :: remove(threads.tail, t)

  end EndGate

  /** Emit the values up to the first one that `isLast` accepts, then complete and cancel `in`. */
  private def takeThrough(in: RxOps[?], effect: RxEvent => RxResult)(
      isLast: Any => Boolean
  ): Cancelable =
    val done = AtomicBoolean(false)
    // A placeholder for the upstream Cancelable, which is set after run(in) returns
    var c = Cancelable.empty
    c =
      run(in) {
        case _ if done.get() =>
          // Some sources (e.g., RxVar, Rx.single) keep emitting after Stop
          RxResult.Stop
        case ev @ OnError(_) =>
          // An error does not end the stream: pass it on without counting it
          effect(ev)
        case OnNext(v) =>
          val last   = isLast(v)
          val result = effect(OnNext(v))
          if !last then
            if !result.toContinue then
              // The downstream stopped early. Forward nothing more, but keep the upstream
              // subscribed so that its own completion still drives operators such as concat.
              done.set(true)
            result
          else
            // Complete right after the last value without waiting for the next upstream event,
            // unless the downstream stopped
            if done.compareAndSet(false, true) && result.toContinue then
              effect(OnCompletion)
            c.cancel
            RxResult.Stop
        case other =>
          if done.compareAndSet(false, true) then
            c.cancel
            effect(other)
          else
            RxResult.Stop
      }
    // The last value may arrive synchronously before run(in) returns
    if done.get() then
      c.cancel
    c

  end takeThrough

  /**
    * The nested stream of flatMap and transformRx, which the next input value replaces, and the end
    * of the operator. After a failure nothing is sent, and the input is cancelled at its next value
    * or error. Its completion still arrives, so that a one-value input (e.g., Rx.future) can run
    * the cleanup that a `concat` in it holds.
    */
  private class NestedSwitch(effect: RxEvent => RxResult):
    val tracker      = NestedStreamTracker()
    private val gate = EndGate(effect)
    // The fields below may be read by another thread
    @volatile
    private var nested = Cancelable.empty

    @volatile
    private var input = Cancelable.empty

    // Set when the input completes: a source that keeps emitting after its end is not followed
    @volatile
    private var inputEnded = false

    // The input sent an event after the operator's end
    @volatile
    private var inputCancelled = false

    // Set before the input is subscribed
    private var held: HeldInput = null

    def emit(ev: RxEvent): RxResult = gate.emit(ev)

    def cancelNested(): Unit =
      // A cancel may make the stream fail, which must not end the operator
      tracker.replaceNested()
      val c = nested
      nested = Cancelable.empty
      c.cancel

    /** End the operator with a failure. Returns Stop if it has ended already */
    def fail(ev: OnFailure): RxResult =
      gate.end(ev) {
        // Drop the nested stream before cancelling it: a cancel may make it end
        tracker.dropNested()
        cancelNested()
      }

    def completeInput(): RxResult =
      inputEnded = true
      tracker.completeInput(emit)

    def subscribeNested(rx: RxOps[?]): RxResult =
      var toContinue: RxResult = RxResult.Continue
      cancelNested()
      val current = tracker.startNested()
      val c       =
        tracker.subscribing(current) {
          held
            .nestedRunner()
            .run(rx) {
              case ev if gate.isEnded =>
                gate.isThrownOnEnd(ev)
                RxResult.Stop
              case OnCompletion =>
                if tracker.endNested(current) then
                  toContinue = emit(OnCompletion)
                toContinue
              case ev @ OnFailure(_) =>
                // A replaced stream cannot end the operator
                if tracker.isCurrent(current) then
                  toContinue = fail(ev)
                  toContinue
                else
                  RxResult.Stop
              case ev =>
                toContinue = emit(ev)
                toContinue
            }
        }
      // The stream may have been replaced, or the operator ended or cancelled, during the
      // subscription
      if tracker.isCurrent(current) then
        nested = c
      if !tracker.isCurrent(current) || gate.isEnded || gate.isCancelled then
        c.cancel
      toContinue

    end subscribeNested

    def subscribeInput(in: RxOps[?])(onEvent: RxEvent => RxResult): Cancelable =
      held = HeldInput { ev =>
        // A cancel doesn't remove the events that wait
        if valve != null && gate.isCancelled then
          RxResult.Stop
        else if gate.isEnded || inputEnded then
          if gate.isEnded && !ev.isInstanceOf[OnEnd] && !gate.isThrownOnEnd(ev) then
            inputCancelled = true
            input.cancel
          RxResult.Stop
        else
          onEvent(ev)
      }
      input = held.subscribe(in)
      // The event may have come before the subscription was assigned
      if inputCancelled then
        input.cancel
      Cancelable { () =>
        gate.cancel()
        nested.cancel
        input.cancel
      }

  end NestedSwitch

  /**
    * The delivery of an operator whose events may come from several threads (merge, parFlatMap,
    * join, zip). One thread at a time owns it, and events of other threads wait in a queue that the
    * owner drains. The lock guards only state: no downstream, source, or cancel is called under it,
    * and no thread waits for another's delivery, so operators that reach into each other cannot
    * deadlock on it.
    */
  private abstract class OwnerDelivery:
    protected type Q >: Null <: QueuedEvent

    // The fields below are guarded by this. The thread that is delivering, or null
    protected var owner: Thread = null
    // Empty when there is no owner
    protected val queue = mutable.Queue.empty[Q]

    // Deliver a queued event of this thread
    protected def sendOwn(q: Q): RxResult

    // Deliver a queued event of another thread. Only fatal exceptions may be thrown
    protected def sendOfOtherThread(q: Q): Unit

    private def dequeue(): Q = synchronized {
      if queue.isEmpty then
        null
      else
        queue.dequeue()
    }

    // Deliver the queued events until `target` is delivered, possibly by a delivery nested in an
    // earlier one. Stop if it was dropped
    protected def drainUpTo(target: Q): RxResult =
      var next: Q = null
      while target.answer == null && target.thrown == null && {
          next = dequeue()
          next != null
        }
      do
        sendQueued(next)
      if target.thrown != null then
        throw target.thrown
      else if target.answer != null then
        target.answer
      else
        RxResult.Stop

    // One lock covers the empty check and the release, so no event gets in between
    private def dequeueOrRelease(): Q = synchronized {
      val next = dequeue()
      if next == null then
        owner = null
      next
    }

    protected def drainAndRelease(): Unit =
      var fatal: Throwable = null
      var next             = dequeueOrRelease()
      while next != null do
        try
          sendQueued(next)
        catch
          case e: Throwable =>
            // Release the ownership first, so that other threads can still deliver
            if fatal == null then
              fatal = e
            else if fatal ne e then
              fatal.addSuppressed(e)
        next = dequeueOrRelease()
      if fatal != null then
        throw fatal

    private def sendQueued(q: Q): Unit =
      if q.reentrant then
        try
          q.answer = sendOwn(q)
        catch
          case e: Throwable =>
            q.thrown = e
      else
        sendOfOtherThread(q)

    protected def reportFailure(body: => Any): Unit =
      try
        body
      catch
        case NonFatal(e) =>
          RxRunner.reportUnhandled(e)

  end OwnerDelivery

  /**
    * Joins streams that may run concurrently (merge, parFlatMap) into one downstream. The streams
    * may emit from different threads: one thread at a time owns the delivery, and events of other
    * threads wait in a queue that the owner drains. The downstream and the streams' cancels are
    * called outside the lock, so operators that reach into each other cannot deadlock on it. The
    * operator completes when every opened slot has ended. An error the downstream recovers from
    * ends only the failing slot, as in flatMap. An `OnError` passes. An `OnFailure` of a slot, a
    * downstream `Stop`, or a cancellation stops the operator: running streams are cancelled and
    * later events are dropped.
    */
  private class FanIn(effect: RxEvent => RxResult) extends OwnerDelivery:
    class Slot:
      var cancelable: Cancelable = Cancelable.empty
      // Set when the slot's stream is cancelled while the operator keeps running; later values
      // from it are dropped, and a subscription attached afterwards is cancelled
      @volatile
      var cancelled = false

      // Set when an error that ends this slot is queued: the slot ends once the error is delivered,
      // and its later events are dropped
      @volatile
      var failing = false

      // Set by the first end
      var ended = false

    /**
      * An event that arrived during a delivery. If `slot` is not null, it ends after an OnError, or
      * when a value's delivery fails.
      */
    protected class Queued(ev: RxEvent, val slot: Slot, val beforeEnd: () => Unit)
        extends QueuedEvent(ev)

    override protected type Q = Queued

    private val running = mutable.LinkedHashSet.empty[Slot]
    // Accepts no more events: an end was accepted, the downstream stopped, or it was cancelled
    @volatile
    private var stopped = false

    // The downstream stopped, or the operator was cancelled: queued events are not delivered either
    @volatile
    private var dropped = false

    def isStopped: Boolean = stopped

    /**
      * Register a stream before starting it. None if the operator has already stopped
      */
    def open(): Option[Slot] = synchronized {
      if stopped then
        None
      else
        val slot = Slot()
        running += slot
        Some(slot)
    }

    /**
      * Keep the subscription of a running slot, or cancel it if the operator has already stopped
      */
    def attach(slot: Slot, c: Cancelable): Unit =
      val keep = synchronized {
        if !stopped && running.contains(slot) then
          slot.cancelable = c
        !stopped && !slot.cancelled
      }
      if !keep then
        c.cancel

    def result: RxResult =
      if isStopped then
        RxResult.Stop
      else
        RxResult.Continue

    def next(ev: OnNext): RxResult = deliver(ev)

    /**
      * Forward a value of a slot that ends, after `beforeEnd`, if the delivery fails when its
      * source is no longer there to report it
      */
    def next(slot: Slot, ev: OnNext, beforeEnd: () => Unit): RxResult =
      if slot.cancelled || slot.failing then
        result
      else
        deliver(ev, slot, beforeEnd)

    /**
      * Forward an error from a slot's stream. An `OnFailure` ends the whole operator with that
      * failure: the other slots are cancelled. An `OnError` is passed on and the slot keeps
      * running, unless `endSlot` is set: then the slot's stream is cancelled and ends, so
      * parFlatMap hands its permit on.
      */
    def error(
        slot: Slot,
        ev: RxEvent,
        beforeEnd: () => Unit = () => (),
        endSlot: Boolean = false
    ): RxResult =
      ev match
        case _ if slot.failing =>
          result
        case _: OnEnd =>
          // Cancel the other streams also when the downstream throws
          try deliver(ev)
          finally cancelRunning()
        case _ if endSlot =>
          deliver(ev, slot, beforeEnd)
        case _ =>
          deliver(ev)

    private def failSlot(slot: Slot, beforeEnd: () => Unit): Unit =
      // End the slot once: a source may still deliver an event after its end
      val c = synchronized {
        if slot.cancelled || slot.ended then
          None
        else
          slot.cancelled = true
          Some(slot.cancelable)
      }
      c.foreach { c =>
        c.cancel
        endSlot(slot, beforeEnd)
      }

    /**
      * End a slot after running `beforeEnd`, which may open other slots. Reports OnCompletion when
      * no slot is left
      */
    def end(slot: Slot, beforeEnd: () => Unit = () => ()): RxResult =
      if slot.failing then
        result
      else
        endSlot(slot, beforeEnd)

    private def endSlot(slot: Slot, beforeEnd: () => Unit): RxResult =
      // A slot ends once: a cancelled stream may still report its end, which must not release
      // parFlatMap's permit again
      val first = synchronized {
        val first = !slot.ended
        slot.ended = true
        first
      }
      if !first then
        result
      else
        beforeEnd()
        val last = synchronized {
          running -= slot
          running.isEmpty
        }
        if last then
          deliver(OnCompletion)
          RxResult.Stop
        else
          result

    def cancelable: Cancelable = Cancelable { () =>
      stop()
      cancelRunning()
    }

    // Drop the queue, and accept nothing more
    private def stop(): Unit = synchronized {
      stopped = true
      dropped = true
      queue.clear()
    }

    /**
      * Deliver an event now, or leave it to the thread that is delivering. A re-entrant event is
      * delivered before this returns, after the events queued before it. A queued event answers
      * Continue, since the downstream has not answered yet. If `slot` is given, an OnError ends it
      * after the delivery, and so does a queued value whose delivery fails.
      */
    private def deliver(
        ev: RxEvent,
        slot: Slot = null,
        beforeEnd: () => Unit = () => ()
    ): RxResult =
      val me       = Thread.currentThread()
      val isEnd    = ev.isInstanceOf[OnEnd]
      val endsSlot = slot != null && ev.isInstanceOf[OnError]
      var accepted = false
      // This thread is, or becomes, the owner
      var mine      = false
      var outermost = false
      // Set if events queued before this one come first
      var queued: Queued = null
      synchronized {
        if !stopped then
          accepted = true
          if isEnd then
            stopped = true
          outermost = owner == null
          mine = outermost || (owner eq me)
          if outermost then
            owner = me
          else if !mine || queue.nonEmpty then
            queued = Queued(ev, slot, beforeEnd)
            queued.reentrant = mine
            queue.enqueue(queued)
            if !mine && endsSlot then
              slot.failing = true
      }
      if !accepted then
        RxResult.Stop
      else if mine then
        val r =
          try
            if queued == null then
              send(ev)
            else
              drainUpTo(queued)
          finally
            if outermost then
              drainAndRelease()
        if endsSlot then
          failSlot(slot, beforeEnd)
          r && result
        else
          r
      else if isEnd then
        RxResult.Stop
      else
        RxResult.Continue

    end deliver

    private def send(ev: RxEvent): RxResult =
      val r = effect(ev)
      // The downstream stopped: cancel every running stream. An end has closed the operator already
      if !r.toContinue && !ev.isInstanceOf[OnEnd] then
        stop()
        cancelRunning()
      r

    override protected def sendOwn(q: Queued): RxResult = send(q.ev)

    /**
      * Deliver an event of another thread. An exception of the downstream must not reach the source
      * that this thread is running, so a value's exception becomes an OnError, as sources do, and
      * others are reported.
      */
    override protected def sendOfOtherThread(q: Queued): Unit =
      var endsSlot = false
      q.ev match
        case ev: OnNext =>
          try
            send(ev)
          catch
            case NonFatal(e) =>
              endsSlot = true
              if !dropped then
                reportFailure(send(OnError(e)))
        case ev =>
          endsSlot = ev.isInstanceOf[OnError]
          reportFailure(send(ev))
      if endsSlot && q.slot != null then
        reportFailure(failSlot(q.slot, q.beforeEnd))

    private def cancelRunning(): Unit =
      val toCancel = synchronized {
        val cs = running.toList.map(_.cancelable)
        running.clear()
        cs
      }
      toCancel.foreach(_.cancel)

  end FanIn

end RxRunner
