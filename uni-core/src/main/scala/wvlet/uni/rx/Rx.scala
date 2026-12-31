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

import java.util.concurrent.TimeUnit
import wvlet.uni.log.LogSupport
import wvlet.uni.util.LazyF0
import wvlet.uni.util.Result

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.language.higherKinds
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

/**
  * A common interface for Rx and RxOption operators
  * @tparam A
  */
trait RxOps[+A]:
  self =>
  import Rx.*

  def parents: Seq[RxOps[?]]

  def toRx: Rx[A]

  /**
    * Recover from a known error and emit a replacement value
    */
  def recover[U >: A](f: PartialFunction[Throwable, U]): Rx[U] = RecoverOp(this, f)

  /**
    * Recover from a known error and emit replacement values from a given Rx
    */
  def recoverWith[U >: A](f: PartialFunction[Throwable, RxOps[U]]): Rx[U] = RecoverWithOp(this, f)

  /**
    * Reify each upstream event as a [[wvlet.uni.util.Result]] so errors are delivered as values.
    * `OnNext(v)` becomes `Result.Success(v)`, and the first `OnError(e)` or `OnFailure(e)` becomes
    * `Result.Failure(e)` followed by `OnCompletion`. The resulting stream never fails, so
    * downstream operators like `toSeq` and `lastOption` work on failing sources.
    */
  def materialize: Rx[Result[A]] = MaterializeOp(this)

  /**
    * Applies `f` to the value for having a side effect, and return the original value.
    *
    * This method is useful for debugging Rx chains. For example:
    *
    * {{{
    *   rx.tapOn {
    *     case Success(v) => debug(s"received \${v}")
    *     case Failure(e) => error(s"request failed", e)
    *   }
    * }}}
    *
    * @param f
    *   partial function for the side effect
    * @return
    *   the original Rx event
    */
  def tapOn(f: PartialFunction[Try[A], Unit]): Rx[A] = TapOnOp(this, f)

  /**
    * Applies `f` to the value for having a side effect, and return the original value.
    *
    * The difference from [[tapOn]] is that this method will not receive an input failure.
    *
    * @param f
    *   side-effect function used when observing a value
    * @return
    *   the original Rx event
    */
  def tap(f: A => Unit): Rx[A] = tapOn({ case Success(v) =>
    f(v)
  })

  /**
    * Applies `f` to the error if it happens, and return the original value.
    *
    * This method is useful for logging the error.
    *
    * @param f
    *   side-effect function used when observing an error
    * @return
    *   the original Rx event
    */
  def tapOnFailure(f: Throwable => Unit): Rx[A] = tapOn({ case Failure(e) =>
    f(e)
  })

  /**
    * Run `f` when a subscription is cancelled before the stream ends (`OnCompletion` or
    * `OnFailure`), for example to abort a request or tell a server to stop a stream. `f` runs at
    * most once per subscription, and not when the stream ends by itself.
    *
    * {{{
    *   source.onCancel(controller.abort())
    * }}}
    *
    * Operators that cancel their upstream, such as `take(n)`, also run `f`. A throw in `f` is
    * logged, not rethrown, so cancelling never fails.
    */
  def onCancel(f: => Unit): Rx[A] = OnCancelOp(this, () => f)

  /**
    * Evaluate this Rx[A] and apply the given effect function to each value. The run stops at the
    * end of the stream (`OnCompletion` or `OnFailure`) or at the first `OnError`. An error, which
    * arrives as `OnFailure(e)`, is thrown.
    */
  def run[U](effect: A => U = Rx.doNothing): Cancelable =
    RxRunner.run(self) {
      case OnNext(v) =>
        effect(v.asInstanceOf[A])
      case OnFailure(e) =>
        throw e
      case OnCompletion =>
      // do nothing
    }

  /**
    * Keep evaluating Rx[A] after an error, until the stream ends with `OnCompletion` or
    * `OnFailure`, or is cancelled. The effect receives values only: an `OnError` or `OnFailure` is
    * logged as a warning, never thrown. Handle errors in the chain with `recover`, or use
    * `RxRunner.runContinuously` to receive every event.
    */
  def runContinuously[U](effect: A => U = Rx.doNothing): Cancelable =
    RxRunner.runContinuously(this) {
      case OnNext(v) =>
        effect(v.asInstanceOf[A])
      case OnError(e) =>
        RxRunner.reportUnhandled(e)
      case OnFailure(e) =>
        RxRunner.reportUnhandled(e)
      case OnCompletion =>
      // do nothing
    }

  /**
    * Same as [[runContinuously]]: values go to `subscriber`, and an unhandled error is logged.
    */
  def subscribe[U](subscriber: A => U = Rx.doNothing): Cancelable = runContinuously(subscriber)

  /**
    * Await the completion of the first Rx result. This method is available on the JVM and Scala
    * Native. On Scala.js, it throws UnsupportedOperationException.
    *
    * Note: Generally speaking, blocking operations should be avoided in reactive programming. Use
    * this method only for testing purpose. Both airframe-http and AirSpec supports evaluating Rx[X]
    * result (async) in a non-blocking way.
    * @return
    *   the result
    */
  def await: A = compat.await(self)

end RxOps

/**
  * The base reactive stream interface that can receive events from upstream operators and chain
  * next actions using Scala-collection like operators (e.g., map, filter, etc.)
  */
trait Rx[+A] extends RxOps[A]:

  /**
    * Wait for the end of the stream and return all of its values, or throw its first error. Values
    * may arrive on other threads.
    *
    * This blocks forever on a stream that doesn't end, such as an [[RxVar]]. It is not available in
    * Scala.js, which can't block.
    */
  def toSeq: Seq[A] = compat.toSeq(this)

  import Rx.*

  override def toRx: Rx[A]                                             = this
  def toOption[X, A1 >: A](implicit ev: A1 <:< Option[X]): RxOption[X] = RxOptionOp(
    this.asInstanceOf[Rx[Option[X]]]
  )

  def withName(name: String): Rx[A] = NamedOp(this, name)

  /**
    * Applies `f` to the input value and return the result.
    * @param f
    * @tparam B
    * @return
    */
  def map[B](f: A => B): Rx[B] = MapOp(this, f)

  /**
    * Applies `f` to the input value that produces another Rx stream. This method is an alias of
    * flatMap(f)
    * @param f
    * @tparam B
    * @return
    */
  def mapToRx[B](f: A => RxOps[B]): Rx[B] = FlatMapOp(this, f)

  /**
    * Applies `f` to the input value that produces another Rx stream.
    * @param f
    * @tparam B
    * @return
    */
  def flatMap[B](f: A => RxOps[B]): Rx[B] = FlatMapOp(this, f)

  /**
    * Applies the given filter and emit the value only when the filter condition matches
    * @param f
    * @return
    */
  def filter(f: A => Boolean): Rx[A] = FilterOp(this, f)

  /**
    * An alias of filter
    * @param f
    * @return
    */
  def withFilter(f: A => Boolean): Rx[A] = FilterOp(this, f)

  /**
    * An alias of filter
    * @param conf
    * @return
    */
  def when(cond: A => Boolean): Rx[A] = FilterOp(this, cond)

  /**
    * Combine two Rx streams to form a sequence of pairs. This will emit a new pair when both of the
    * streams are updated.
    */
  def zip[B](other: RxOps[B]): Rx[(A, B)] = Rx.zip(this, other)

  /**
    * Combine three Rx streams to form a sequence of triples. This will emit a new triple when all
    * of the streams are updated.
    * @param b
    * @param c
    * @tparam B
    * @tparam C
    * @return
    */
  def zip[B, C](b: RxOps[B], c: RxOps[C]): Rx[(A, B, C)] = Rx.zip(this, b, c)

  /**
    * Combine four Rx streams to form a sequence of quadruples. This will emit a new quadruple when
    * all of the streams are updated.
    * @param b
    * @param c
    * @param d
    * @tparam B
    * @tparam C
    * @tparam D
    * @return
    */
  def zip[B, C, D](b: RxOps[B], c: RxOps[C], d: RxOps[D]): Rx[(A, B, C, D)] = Rx.zip(this, b, c, d)

  /**
    * Combine five Rx streams to form a sequence of quintuples. This will emit a new quintuple when
    * all of the streams are updated.
    * @param b
    * @param c
    * @param d
    * @param e
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @return
    */
  def zip[B, C, D, E](b: RxOps[B], c: RxOps[C], d: RxOps[D], e: RxOps[E]): Rx[(A, B, C, D, E)] = Rx
    .zip(this, b, c, d, e)

  def zip[B, C, D, E, F](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ): Rx[(A, B, C, D, E, F)] = Rx.zip(this, b, c, d, e, f)

  def zip[B, C, D, E, F, G](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ): Rx[(A, B, C, D, E, F, G)] = Rx.zip(this, b, c, d, e, f, g)

  def zip[B, C, D, E, F, G, H](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ): Rx[(A, B, C, D, E, F, G, H)] = Rx.zip(this, b, c, d, e, f, g, h)

  def zip[B, C, D, E, F, G, H, I](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ): Rx[(A, B, C, D, E, F, G, H, I)] = Rx.zip(this, b, c, d, e, f, g, h, i)

  def zip[B, C, D, E, F, G, H, I, J](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ): Rx[(A, B, C, D, E, F, G, H, I, J)] = Rx.zip(this, b, c, d, e, f, g, h, i, j)

  /**
    * Emit a new output if one of Rx[A] or Rx[B] is changed.
    *
    * This method is useful when you need to monitor multiple Rx objects.
    *
    * Using joins will be more intuitive than nesting multiple Rx operators like Rx[A].map { x =>
    * ... Rx[B].map { ...} }.
    */
  def join[B](other: RxOps[B]): Rx[(A, B)] = Rx.join(this, other)

  /**
    * Emit a new output if one of Rx[A], Rx[B], or Rx[C] is changed.
    * @param b
    * @param c
    * @tparam B
    * @tparam C
    * @return
    */
  def join[B, C](b: RxOps[B], c: RxOps[C]): Rx[(A, B, C)] = Rx.join(this, b, c)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], or Rx[D] is changed.
    * @param b
    * @param c
    * @param d
    * @tparam B
    * @tparam C
    * @tparam D
    * @return
    */
  def join[B, C, D](b: RxOps[B], c: RxOps[C], d: RxOps[D]): Rx[(A, B, C, D)] = Rx.join(
    this,
    b,
    c,
    d
  )

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], or Rx[E] is changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @return
    */
  def join[B, C, D, E](b: RxOps[B], c: RxOps[C], d: RxOps[D], e: RxOps[E]): Rx[(A, B, C, D, E)] = Rx
    .join(this, b, c, d, e)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], Rx[E], or Rx[F] is changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @param f
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @tparam F
    * @return
    */
  def join[B, C, D, E, F](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ): Rx[(A, B, C, D, E, F)] = Rx.join(this, b, c, d, e, f)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], Rx[E], Rx[F], or Rx[G] is changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @param f
    * @param g
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @tparam F
    * @tparam G
    * @return
    */
  def join[B, C, D, E, F, G](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ): Rx[(A, B, C, D, E, F, G)] = Rx.join(this, b, c, d, e, f, g)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], Rx[E], Rx[F], Rx[G], or Rx[H] is
    * changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @param f
    * @param g
    * @param h
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @tparam F
    * @tparam G
    * @tparam H
    * @return
    */
  def join[B, C, D, E, F, G, H](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ): Rx[(A, B, C, D, E, F, G, H)] = Rx.join(this, b, c, d, e, f, g, h)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], Rx[E], Rx[F], Rx[G], Rx[H], or Rx[I]
    * is changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @param f
    * @param g
    * @param h
    * @param i
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @tparam F
    * @tparam G
    * @tparam H
    * @tparam I
    * @return
    */
  def join[B, C, D, E, F, G, H, I](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ): Rx[(A, B, C, D, E, F, G, H, I)] = Rx.join(this, b, c, d, e, f, g, h, i)

  /**
    * Emit a new output if one of Rx[A], Rx[B], Rx[C], Rx[D], Rx[E], Rx[F], Rx[G], Rx[H], Rx[I], or
    * Rx[J] is changed.
    * @param b
    * @param c
    * @param d
    * @param e
    * @param f
    * @param g
    * @param h
    * @param i
    * @param j
    * @tparam B
    * @tparam C
    * @tparam D
    * @tparam E
    * @tparam F
    * @tparam G
    * @tparam H
    * @tparam I
    * @tparam J
    * @return
    */
  def join[B, C, D, E, F, G, H, I, J](
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ): Rx[(A, B, C, D, E, F, G, H, I, J)] = Rx.join(this, b, c, d, e, f, g, h, i, j)

  /**
    * Combine Rx stream and Future operators.
    *
    * This method is useful when you need to call RPC multiple times and chain the next operation
    * after receiving the response.
    * {{{
    * Rx.intervalMillis(1000)
    *   .andThen { i => callRpc(...) } // Returns Future
    *   .map { (rpcReturnValue) => ... } // Use the Future response
    * }}}
    */
  def andThen[B](f: A => Future[B])(implicit ex: ExecutionContext): Rx[B] = this.flatMap(a =>
    Rx.future(f(a))
  )

  /**
    * Transform the input value by wrapping it with Try regardless of success or failure. This is
    * useful when you need to handle both success and failure cases in the same way.
    */
  def transformRx[B](f: Try[A] => RxOps[B]): Rx[B] = TransformRxOp(this, f)

  /**
    * Transform a Success(v) or Failure(Throwable) input with a given function.
    * @param f
    * @tparam B
    * @return
    */
  def transform[B](f: Try[A] => B): Rx[B] = TransformOp(this, f)

  /**
    * Transform the input value by wrapping it with Try regardless of success or failure. This is
    * useful when you need to add a post-processing step after handling success and failure cases.
    */
  def transformTry[B](f: Try[A] => Try[B]): Rx[B] = TransformTryOp(this, f)

  /**
    * Transform a specific type of an exception into another exception. This is useful for handling
    * exceptions.
    * @param f
    * @return
    */
  def transformFailure(f: PartialFunction[Throwable, Throwable]): Rx[A] = transformTry[A] {
    case Failure(ex) if f.isDefinedAt(ex) =>
      Failure(f.apply(ex))
    case other =>
      other
  }

  /**
    * Emit an accumulated value for each upstream value: `f(acc, a)`, where `acc` starts at `init`
    * and becomes each result in turn. `init` itself isn't emitted; add `startWith(init)` for that.
    * Each subscription keeps its own accumulator.
    *
    * {{{
    *   Rx.fromSeq(Seq(1, 2, 3)).scan(0)(_ + _) // 1, 3, 6
    * }}}
    */
  def scan[B](init: B)(f: (B, A) => B): Rx[B] = ScanOp(this, init, f)

  /**
    * Emit the first value, then each value that differs (`!=`) from the previous one. A value equal
    * to an earlier one is emitted again after a different value. Each subscription keeps its own
    * previous value.
    *
    * An `RxVar` already skips an equal value, but an `Rx` derived from it doesn't:
    *
    * {{{
    *   state.map(_.title).changes // only when the title changes
    * }}}
    */
  def changes: Rx[A] = ChangesOp(this, identity[A])

  /**
    * Skip a value whose `key` equals (`==`) that of the previous value.
    */
  def changesBy[K](key: A => K): Rx[A] = ChangesOp(this, key)

  def concat[A1 >: A](other: Rx[A1]): Rx[A1] = Rx.concat(this, other)
  def lastOption: RxOption[A]                = LastOp(this).toOption

  /**
    * Cache the last item, and emit the cached value if available.
    *
    * The cached value will be preserved to the operator itself even after cancelling the
    * subscription. Re-subscription of this operator will immediately return the cached value to the
    * downstream operator.
    *
    * This operator is useful if we need to involve time-consuming process, and want to reuse the
    * last result: <code> val v = Rx.intervalMillis(1000).map(i => (heavy process)).cache
    *
    * v.map { x => ... } </code>
    */
  def cache[A1 >: A]: RxCache[A1] = CacheOp(this)

  /**
    * Take an event up to <i>n</i> elements. This may receive fewer events than n if the upstream
    * operator completes before generating <i>n</i> elements. The stream completes right after the
    * <i>n</i>-th element, and the upstream subscription is cancelled. If n <= 0, it completes
    * immediately without subscribing to the upstream.
    */
  def take(n: Long): Rx[A] = TakeOp(this, n)

  /**
    * Emit the values up to and including the first one that `isLast` accepts, then complete and
    * cancel this source, as [[take]] does. A failure raised downstream only stops the source from
    * being read; this also releases what it holds, such as a connection.
    */
  private[uni] def takeThrough(isLast: A => Boolean): Rx[A] = TakeThroughOp(this, isLast)

  /**
    * Emit the first item of the source within each sampling period. For example, this is useful to
    * prevent double-clicks of buttons.
    */
  def throttleFirst(timeWindow: Long, unit: TimeUnit = TimeUnit.MILLISECONDS)(using
      time: RxTimeProvider
  ): Rx[A] = ThrottleFirstOp[A](this, timeWindow, unit, time)

  /**
    * Emit the most recent item of the source within periodic time intervals. An interval without a
    * new item emits nothing. A new item is emitted even when it equals the previously emitted one.
    */
  def throttleLast(timeWindow: Long, unit: TimeUnit = TimeUnit.MILLISECONDS)(using
      time: RxTimeProvider
  ): Rx[A] = ThrottleLastOp[A](this, timeWindow, unit, time)

  /**
    * Emit the most recent item of the source within periodic time intervals. An interval without a
    * new item emits nothing. A new item is emitted even when it equals the previously emitted one.
    */
  def sample(timeWindow: Long, unit: TimeUnit = TimeUnit.MILLISECONDS)(using
      time: RxTimeProvider
  ): Rx[A] = ThrottleLastOp[A](this, timeWindow, unit, time)

  /**
    * Emit the most recent item once the source has been quiet for the given time. Each new item
    * restarts the wait. For example, use this to search after typing stops; `flatMap` then cancels
    * the search of an older query:
    *
    * {{{
    *   query.debounce(300).flatMap(q => search(q))
    * }}}
    *
    * When the source ends, an item still waiting is emitted before the `OnCompletion` or
    * `OnFailure`. An `OnError` passes at once and leaves the waiting item. Cancelling drops it.
    */
  def debounce(quietTime: Long, unit: TimeUnit = TimeUnit.MILLISECONDS)(using
      time: RxTimeProvider
  ): Rx[A] = DebounceOp[A](this, quietTime, unit, time)

  /**
    * Emit the most recent item of the source at most once per frame of the [[RxFrameProvider]], so
    * a burst of updates within one frame yields only its last value. In a browser a frame is a
    * `requestAnimationFrame` callback. When the source ends, a value still waiting for its frame is
    * emitted before the `OnCompletion` or `OnFailure`.
    */
  def sampleFrame(using frames: RxFrameProvider): Rx[A] = SampleFrameOp[A](this, frames)

  /**
    * Emit the given item first before returning the items from the source.
    */
  def startWith[A1 >: A](a: A1): Rx[A1] = Rx.concat(Rx.single(a), this)

  /**
    * Emit the given items first before returning the items from the source.
    */
  def startWith[A1 >: A](lst: Seq[A1]): Rx[A1] = Rx.concat(Rx.fromSeq(lst), this)

  /**
    * Timeout the computation if no event is received within the specified duration. The timeout
    * applies only until the first event arrives; once the first event is received, the timeout is
    * cancelled and subsequent events are passed through without timeout. If the timeout is reached
    * before the first event, the computation is cancelled and the stream ends with
    * `OnFailure(TimeoutException)`: no event follows it.
    *
    * Note: This operator is designed for single-value or first-event timeout scenarios. For
    * timeout-between-emissions behavior, consider using other operators like throttle or sample.
    *
    * @param duration
    *   the timeout duration
    * @param unit
    *   the time unit for the duration
    * @return
    *   an Rx that emits events, or fails with a TimeoutException if the first event doesn't arrive
    *   in time
    */
  def timeout(duration: Long, unit: TimeUnit = TimeUnit.MILLISECONDS)(using
      time: RxTimeProvider
  ): Rx[A] = TimeoutOp(this, duration, unit, time)

end Rx

/**
  * Rx[A] with a caching capability
  * @tparam A
  */
trait RxCache[A] extends Rx[A]:

  /**
    * Get the current cached value if exists
    */
  def getCurrent: Option[A]

  /**
    * Discard the cached value after the given duration.
    */
  def expireAfterWrite(time: Long, unit: TimeUnit): RxCache[A]

  /**
    * Set a custom ticker. Use this only for testing purpose
    */
  def withTicker(ticker: Ticker): RxCache[A]

object Rx extends LogSupport:
  private[rx] def doNothing[U]: Function[Any, U] = (x: Any) => null.asInstanceOf[U]

  /**
    * Provide a constant value by immediately evaluating the given input
    */
  def const[A](v: => A): Rx[A] =
    // wrap the value with Try to propagate exception through Rx
    fromTry(Try(v))

  /**
    * Create a lazily evaluated single value. A difference from Rx.const is that the value will be
    * evaluated only when the value is requested.
    */
  def single[A](v: => A): Rx[A]         = SingleOp(LazyF0.apply(v))
  def exception[A](e: Throwable): Rx[A] = fromTry(Failure[A](e))

  /**
    * Create a sequence of values from Seq[A]
    */
  def fromSeq[A](lst: => Seq[A]): Rx[A] = SeqOp(LazyF0(lst))

  /**
    * Emit the elements of an iterator, reading each one only after the downstream has handled the
    * one before, so the input never has to fit in memory. Each subscription evaluates `it` again.
    *
    * An iterator over a file or a connection has to be closed: use [[fromResource]] for it.
    */
  def fromIterator[A](it: => Iterator[A]): Rx[A] = IteratorOp(() => (it, () => ()))

  /**
    * Run `body` with the first value of `acquire`, and run `cleanups` in order, exactly once:
    * before the end of the body's stream is reported, or when the run is cancelled or the
    * downstream wants no more values. Values pass through as they come. The end waits for the
    * cleanups, and becomes an `OnFailure` if one of them fails. A cancel never interrupts a
    * cleanup.
    */
  private[uni] def bracket[A, B](acquire: RxOps[A], cleanups: Seq[A => RxOps[?]])(
      body: A => RxOps[B]
  ): Rx[B] = BracketOp(acquire, cleanups, body)

  /**
    * Open a resource and emit the elements that `read` returns for it, reading each one only after
    * the downstream has handled the one before. Each subscription opens its own resource, and
    * closes it when the stream completes or fails, when the subscription is cancelled, or when the
    * downstream wants no more elements (such as `take(n)`).
    * {{{
    * Rx.fromResource(scala.io.Source.fromFile("data.txt"))(_.getLines())
    * }}}
    *
    * A read in progress is not interrupted: a cancel closes the resource once the read returns.
    */
  def fromResource[R <: AutoCloseable, A](open: => R)(read: R => Iterator[A]): Rx[A] = IteratorOp {
    () =>
      val resource = open
      try
        (read(resource), () => resource.close())
      catch
        case e: Throwable =>
          try
            resource.close()
          catch
            case NonFatal(ce) if ce ne e =>
              e.addSuppressed(ce)
          throw e
  }

  def fromTry[A](t: Try[A]): Rx[A] = TryOp(LazyF0(t))

  /**
    * Convert a [[wvlet.uni.util.Result]] into a single-element Rx. `Failure(e)` ends the stream
    * with `OnFailure(e)`.
    */
  def fromResult[A](r: Result[A]): Rx[A] =
    r match
      case Result.Success(v) =>
        single(v)
      case Result.Failure(e) =>
        exception(e)

  /**
    * Create a sequence of values
    */
  def sequence[A](values: A*): Rx[A] = fromSeq(values)
  def empty[A]: Rx[A]                = fromSeq(Seq.empty)

  @deprecated(message = "Use Rx.variable instead", since = "20.9.2")
  def apply[A](v: A): RxVar[A] = variable(v)

  def variable[A](v: A): RxVar[A]                     = new RxVar(v)
  def optionVariable[A](v: Option[A]): RxOptionVar[A] = variable(v).toOption
  def option[A](v: => Option[A]): RxOption[A]         = RxOptionOp(single(v))
  def some[A](v: => A): RxOption[A]                   = option(Some(v))
  val none: RxOption[Nothing]                         = option(None)

  /**
    * Derive state from other state. The inputs are listed, as for `join`, and have a current value:
    * an `RxVar`, an `RxOptionVar`, or another computed. `compute` runs once per change, shared by
    * all subscribers, and must only compute a value: it can't write state or read unlisted state.
    *
    * {{{
    *   val total = Rx.computed(price, quantity)(_ * _)
    *   total.get
    * }}}
    */
  def computed[A, Z](a: RxState[A])(compute: A => Z): RxComputed[Z] = RxComputed(
    Seq(a),
    v => compute(v(0).asInstanceOf[A])
  )

  def computed[A, B, Z](a: RxState[A], b: RxState[B])(compute: (A, B) => Z): RxComputed[Z] =
    RxComputed(Seq(a, b), v => compute(v(0).asInstanceOf[A], v(1).asInstanceOf[B]))

  def computed[A, B, C, Z](a: RxState[A], b: RxState[B], c: RxState[C])(
      compute: (A, B, C) => Z
  ): RxComputed[Z] = RxComputed(
    Seq(a, b, c),
    v => compute(v(0).asInstanceOf[A], v(1).asInstanceOf[B], v(2).asInstanceOf[C])
  )

  def computed[A, B, C, D, Z](a: RxState[A], b: RxState[B], c: RxState[C], d: RxState[D])(
      compute: (A, B, C, D) => Z
  ): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D]
      )
  )

  def computed[A, B, C, D, E, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E]
  )(compute: (A, B, C, D, E) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E]
      )
  )

  def computed[A, B, C, D, E, F, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E],
      f: RxState[F]
  )(compute: (A, B, C, D, E, F) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e, f),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E],
        v(5).asInstanceOf[F]
      )
  )

  def computed[A, B, C, D, E, F, G, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E],
      f: RxState[F],
      g: RxState[G]
  )(compute: (A, B, C, D, E, F, G) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e, f, g),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E],
        v(5).asInstanceOf[F],
        v(6).asInstanceOf[G]
      )
  )

  def computed[A, B, C, D, E, F, G, H, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E],
      f: RxState[F],
      g: RxState[G],
      h: RxState[H]
  )(compute: (A, B, C, D, E, F, G, H) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e, f, g, h),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E],
        v(5).asInstanceOf[F],
        v(6).asInstanceOf[G],
        v(7).asInstanceOf[H]
      )
  )

  def computed[A, B, C, D, E, F, G, H, I, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E],
      f: RxState[F],
      g: RxState[G],
      h: RxState[H],
      i: RxState[I]
  )(compute: (A, B, C, D, E, F, G, H, I) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e, f, g, h, i),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E],
        v(5).asInstanceOf[F],
        v(6).asInstanceOf[G],
        v(7).asInstanceOf[H],
        v(8).asInstanceOf[I]
      )
  )

  def computed[A, B, C, D, E, F, G, H, I, J, Z](
      a: RxState[A],
      b: RxState[B],
      c: RxState[C],
      d: RxState[D],
      e: RxState[E],
      f: RxState[F],
      g: RxState[G],
      h: RxState[H],
      i: RxState[I],
      j: RxState[J]
  )(compute: (A, B, C, D, E, F, G, H, I, J) => Z): RxComputed[Z] = RxComputed(
    Seq(a, b, c, d, e, f, g, h, i, j),
    v =>
      compute(
        v(0).asInstanceOf[A],
        v(1).asInstanceOf[B],
        v(2).asInstanceOf[C],
        v(3).asInstanceOf[D],
        v(4).asInstanceOf[E],
        v(5).asInstanceOf[F],
        v(6).asInstanceOf[G],
        v(7).asInstanceOf[H],
        v(8).asInstanceOf[I],
        v(9).asInstanceOf[J]
      )
  )

  def queue[A](): RxSource[A] = new RxQueue[A]()

  def join[A, B](a: RxOps[A], b: RxOps[B]): Rx[(A, B)]                    = JoinOp(a, b)
  def join[A, B, C](a: RxOps[A], b: RxOps[B], c: RxOps[C]): Rx[(A, B, C)] = Join3Op(a, b, c)
  def join[A, B, C, D](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D]): Rx[(A, B, C, D)] =
    Join4Op(a, b, c, d)

  def join[A, B, C, D, E](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E]
  ): Rx[(A, B, C, D, E)] = Join5Op(a, b, c, d, e)

  def join[A, B, C, D, E, F](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ): Rx[(A, B, C, D, E, F)] = Join6Op(a, b, c, d, e, f)

  def join[A, B, C, D, E, F, G](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ): Rx[(A, B, C, D, E, F, G)] = Join7Op(a, b, c, d, e, f, g)

  def join[A, B, C, D, E, F, G, H](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ): Rx[(A, B, C, D, E, F, G, H)] = Join8Op(a, b, c, d, e, f, g, h)

  def join[A, B, C, D, E, F, G, H, I](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ): Rx[(A, B, C, D, E, F, G, H, I)] = Join9Op(a, b, c, d, e, f, g, h, i)

  def join[A, B, C, D, E, F, G, H, I, J](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ): Rx[(A, B, C, D, E, F, G, H, I, J)] = Join10Op(a, b, c, d, e, f, g, h, i, j)

  def zip[A, B](a: RxOps[A], b: RxOps[B]): Rx[(A, B)]                    = ZipOp(a, b)
  def zip[A, B, C](a: RxOps[A], b: RxOps[B], c: RxOps[C]): Rx[(A, B, C)] = Zip3Op(a, b, c)
  def zip[A, B, C, D](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D]): Rx[(A, B, C, D)] =
    Zip4Op(a, b, c, d)

  def zip[A, B, C, D, E](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E]
  ): Rx[(A, B, C, D, E)] = Zip5Op(a, b, c, d, e)

  def zip[A, B, C, D, E, F](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ): Rx[(A, B, C, D, E, F)] = Zip6Op(a, b, c, d, e, f)

  def zip[A, B, C, D, E, F, G](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ): Rx[(A, B, C, D, E, F, G)] = Zip7Op(a, b, c, d, e, f, g)

  def zip[A, B, C, D, E, F, G, H](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ): Rx[(A, B, C, D, E, F, G, H)] = Zip8Op(a, b, c, d, e, f, g, h)

  def zip[A, B, C, D, E, F, G, H, I](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ): Rx[(A, B, C, D, E, F, G, H, I)] = Zip9Op(a, b, c, d, e, f, g, h, i)

  def zip[A, B, C, D, E, F, G, H, I, J](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ): Rx[(A, B, C, D, E, F, G, H, I, J)] = Zip10Op(a, b, c, d, e, f, g, h, i, j)

  /**
    * Combine a sequence of Rx[A] into a single Rx[Seq[A]]
    * @param seq
    * @tparam A
    * @return
    */
  def zip[A](seq: Seq[Rx[A]]): Rx[Seq[A]] =
    if seq.isEmpty then
      Rx.single(Seq.empty[A])
    else
      seq
        .head
        .zip(zip(seq.tail))
        .map { case (head, tail) =>
          head +: tail
        }

  def concat[A, A1 >: A](a: RxOps[A], b: RxOps[A1]): Rx[A1] = ConcatOp(a, b)

  /**
    * Concatenate a sequence of Rx[A] into a single Rx[A]
    * @param seq
    * @tparam A
    * @tparam A1
    * @return
    */
  def concatRx[A, A1 >: A](seq: Seq[RxOps[A1]]): Rx[A1] =
    seq.foldLeft[Rx[A1]](Rx.empty) { (a, b) =>
      concat(a, b)
    }

  /**
    * Periodically trigger an event and report the milliseconds elapsed since the previous tick (or
    * since the subscription, for the first tick). The first tick comes one interval after the
    * subscription. After running Rx with an interval, the cancel method must be called to stop the
    * timer: <code> val c = Rx.interval(...).run { x => ... } c.cancel </code>
    */
  def interval(interval: Long, unit: TimeUnit)(using time: RxTimeProvider): Rx[Long] = IntervalOp(
    interval,
    unit,
    time
  )

  def intervalMillis(intervalMillis: Long)(using time: RxTimeProvider): Rx[Long] = interval(
    intervalMillis,
    TimeUnit.MILLISECONDS
  )

  /**
    * Emits 0 once after the give delay period.
    */
  def timer(interval: Long, unit: TimeUnit)(using time: RxTimeProvider): Rx[Long] = TimerOp(
    interval,
    unit,
    time
  )

  /**
    * Emits 0 once after the give delay period.
    */
  def delay(interval: Long, unit: TimeUnit)(using time: RxTimeProvider): Rx[Long] = timer(
    interval,
    unit
  )

  /**
    * Emit the frame number (0, 1, 2, ...) on every frame of the [[RxFrameProvider]] until
    * cancelled. In a browser a frame is a `requestAnimationFrame` callback.
    */
  def everyFrame(using frames: RxFrameProvider): Rx[Long] = EveryFrameOp(frames)

  /**
    * Emit `()` on the next frame of the [[RxFrameProvider]], then complete. Useful to read the
    * layout after the DOM has been updated.
    */
  def nextFrame(using frames: RxFrameProvider): Rx[Unit] = NextFrameOp(frames)

  private def futureToRx[A](f: Future[A])(using ec: ExecutionContext): RxVar[Option[A]] =
    val v = FutureVar[A]()
    f.onComplete(v.complete)
    v

  /**
    * Mapping a Scala Future into Rx. While the future response is unavailable, it emits Rx.none.
    * When the future is complete, Rx.some(A) will be returned.
    *
    * The difference from Rx.future is that this method can observe the waiting state of the Future
    * response. For example, while this returns None, you can render an icon that represents loading
    * state.
    */
  def fromFuture[A](f: Future[A])(using ec: ExecutionContext): RxOption[A] = futureToRx(f).toOption

  /**
    * Mapping a Scala Future into Rx that emits a value when the future is completed.
    */
  def future[A](f: Future[A])(using ec: ExecutionContext): Rx[A] =
    val v = futureToRx(f)
    v.filter(_.isDefined).map(_.get)

  extension [A](rx: Rx[Seq[A]])
    /**
      * Split a list into one `Rx` per key, so each item can follow its own changes. The result
      * emits the `(key, Rx)` pairs only when the keys change (added, removed, or reordered); a
      * changed item under a kept key is emitted to that key's `Rx` instead, which emits only when
      * the value differs (`!=`).
      *
      * {{{
      *   store.messages.split(_.id) // Rx[Seq[(String, Rx[Message])]]
      * }}}
      *
      * A key keeps the same `Rx` instance while it stays in the list. When the key leaves, or the
      * upstream completes or the subscription is cancelled, its `Rx` completes; a key that comes
      * back gets a new `Rx`. A repeated key keeps only its first item. Each subscription keeps its
      * own key table.
      */
    def split[K](key: A => K): Rx[Seq[(K, Rx[A])]] = SplitOp(rx, key)

  abstract class UnaryRx[I, A] extends Rx[A]:
    def input: RxOps[I]
    override def parents: Seq[RxOps[?]] = Seq(input)

  /**
    * A single value delivered through a callback. On each run, `register` receives a callback that
    * completes this Rx; it may be called synchronously or later from another thread. The callback
    * returns false if the run was cancelled (or already completed) and the result was not
    * delivered, so the caller can hand back what it acquired. `register` returns a Cancelable that
    * unregisters the waiting callback when the run is cancelled.
    *
    * A waiting primitive must return an AsyncOp: RxRunner has no case for an anonymous Rx.
    */
  private[uni] case class AsyncOp[A](register: (Try[A] => Boolean) => Cancelable, name: String)
      extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq.empty
    override def toString: String       = name

  case class SingleOp[A](v: LazyF0[A]) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class SeqOp[A](lst: LazyF0[Seq[A]]) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  /** Each call of `open` returns a new iterator and the function that closes it */
  case class IteratorOp[A](open: () => (Iterator[A], () => Unit)) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  private[uni] case class BracketOp[A, B](
      acquire: RxOps[A],
      cleanups: Seq[A => RxOps[?]],
      body: A => RxOps[B]
  ) extends Rx[B]:
    override def parents: Seq[RxOps[?]] = Seq(acquire)

  case class TryOp[A](v: LazyF0[Try[A]]) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class TransformRxOp[A, B](input: Rx[A], f: Try[A] => RxOps[B]) extends Rx[B]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class TransformOp[A, B](input: Rx[A], f: Try[A] => B) extends Rx[B]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class TransformTryOp[A, B](input: Rx[A], f: Try[A] => Try[B]) extends Rx[B]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class MapOp[A, B](input: Rx[A], f: A => B)            extends UnaryRx[A, B]
  case class FlatMapOp[A, B](input: Rx[A], f: A => RxOps[B]) extends UnaryRx[A, B]
  case class FilterOp[A](input: Rx[A], cond: A => Boolean)   extends UnaryRx[A, A]
  case class ZipOp[A, B](a: RxOps[A], b: RxOps[B])           extends Rx[(A, B)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b)

  case class Zip3Op[A, B, C](a: RxOps[A], b: RxOps[B], c: RxOps[C]) extends Rx[(A, B, C)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c)

  case class Zip4Op[A, B, C, D](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D])
      extends Rx[(A, B, C, D)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d)

  case class Zip5Op[A, B, C, D, E](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D], e: RxOps[E])
      extends Rx[(A, B, C, D, E)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e)

  case class Zip6Op[A, B, C, D, E, F](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ) extends Rx[(A, B, C, D, E, F)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f)

  case class Zip7Op[A, B, C, D, E, F, G](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ) extends Rx[(A, B, C, D, E, F, G)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g)

  case class Zip8Op[A, B, C, D, E, F, G, H](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ) extends Rx[(A, B, C, D, E, F, G, H)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h)

  case class Zip9Op[A, B, C, D, E, F, G, H, I](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ) extends Rx[(A, B, C, D, E, F, G, H, I)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h, i)

  case class Zip10Op[A, B, C, D, E, F, G, H, I, J](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ) extends Rx[(A, B, C, D, E, F, G, H, I, J)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h, i, j)

  case class JoinOp[A, B](a: RxOps[A], b: RxOps[B]) extends Rx[(A, B)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b)

  case class Join3Op[A, B, C](a: RxOps[A], b: RxOps[B], c: RxOps[C]) extends Rx[(A, B, C)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c)

  case class Join4Op[A, B, C, D](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D])
      extends Rx[(A, B, C, D)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d)

  case class Join5Op[A, B, C, D, E](a: RxOps[A], b: RxOps[B], c: RxOps[C], d: RxOps[D], e: RxOps[E])
      extends Rx[(A, B, C, D, E)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e)

  case class Join6Op[A, B, C, D, E, F](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F]
  ) extends Rx[(A, B, C, D, E, F)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f)

  case class Join7Op[A, B, C, D, E, F, G](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G]
  ) extends Rx[(A, B, C, D, E, F, G)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g)

  case class Join8Op[A, B, C, D, E, F, G, H](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H]
  ) extends Rx[(A, B, C, D, E, F, G, H)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h)

  case class Join9Op[A, B, C, D, E, F, G, H, I](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I]
  ) extends Rx[(A, B, C, D, E, F, G, H, I)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h, i)

  case class Join10Op[A, B, C, D, E, F, G, H, I, J](
      a: RxOps[A],
      b: RxOps[B],
      c: RxOps[C],
      d: RxOps[D],
      e: RxOps[E],
      f: RxOps[F],
      g: RxOps[G],
      h: RxOps[H],
      i: RxOps[I],
      j: RxOps[J]
  ) extends Rx[(A, B, C, D, E, F, G, H, I, J)]:
    override def parents: Seq[RxOps[?]] = Seq(a, b, c, d, e, f, g, h, i, j)

  case class ConcatOp[A](first: RxOps[A], next: RxOps[A]) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq(first, next)

  case class ScanOp[A, B](input: RxOps[A], init: B, f: (B, A) => B) extends UnaryRx[A, B]
  case class ChangesOp[A, K](input: RxOps[A], key: A => K)          extends UnaryRx[A, A]

  case class SplitOp[A, K](input: RxOps[Seq[A]], key: A => K)
      extends UnaryRx[Seq[A], Seq[(K, Rx[A])]]

  case class LastOp[A](input: RxOps[A]) extends Rx[Option[A]]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class NamedOp[A](input: RxOps[A], name: String) extends UnaryRx[A, A]:
    override def toString: String = s"${name}:${input}"

  case class RecoverOp[A, U](input: RxOps[A], f: PartialFunction[Throwable, U])
      extends UnaryRx[A, U]

  case class RecoverWithOp[A, U](input: RxOps[A], f: PartialFunction[Throwable, RxOps[U]])
      extends UnaryRx[A, U]

  case class MaterializeOp[A](input: RxOps[A]) extends UnaryRx[A, Result[A]]

  case class TapOnOp[A](input: RxOps[A], f: PartialFunction[Try[A], Unit]) extends UnaryRx[A, A]

  case class OnCancelOp[A](input: RxOps[A], f: () => Unit) extends UnaryRx[A, A]

  case class IntervalOp(interval: Long, unit: TimeUnit, time: RxTimeProvider) extends Rx[Long]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class TimerOp(interval: Long, unit: TimeUnit, time: RxTimeProvider) extends Rx[Long]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class EveryFrameOp(frames: RxFrameProvider) extends Rx[Long]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class NextFrameOp(frames: RxFrameProvider) extends Rx[Unit]:
    override def parents: Seq[RxOps[?]] = Seq.empty

  case class SampleFrameOp[A](input: RxOps[A], frames: RxFrameProvider) extends UnaryRx[A, A]

  case class TakeThroughOp[A](input: RxOps[A], isLast: A => Boolean) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class TakeOp[A](input: RxOps[A], n: Long) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = Seq(input)

  case class ThrottleFirstOp[A](
      input: RxOps[A],
      interval: Long,
      unit: TimeUnit,
      time: RxTimeProvider
  ) extends UnaryRx[A, A]

  case class DebounceOp[A](input: RxOps[A], quietTime: Long, unit: TimeUnit, time: RxTimeProvider)
      extends UnaryRx[A, A]

  case class ThrottleLastOp[A](
      input: RxOps[A],
      interval: Long,
      unit: TimeUnit,
      time: RxTimeProvider
  ) extends UnaryRx[A, A]

  case class TimeoutOp[A](input: RxOps[A], duration: Long, unit: TimeUnit, time: RxTimeProvider)
      extends UnaryRx[A, A]

  /**
    * Exception thrown when a timeout occurs.
    */
  case class TimeoutException(duration: Long, unit: TimeUnit)
      extends Exception(s"Operation timed out after ${duration} ${unit.toString.toLowerCase}")

  case class CacheOp[A](
      input: RxOps[A],
      var lastValue: Option[A] = None,
      var lastUpdatedNanos: Long = System.nanoTime(),
      expirationAfterWriteNanos: Option[Long] = None,
      ticker: Ticker = Ticker.systemTicker
  ) extends UnaryRx[A, A]
      with RxCache[A]:
    override def getCurrent: Option[A]                                    = lastValue
    override def expireAfterWrite(time: Long, unit: TimeUnit): RxCache[A] = this.copy(
      expirationAfterWriteNanos = Some(unit.toNanos(time))
    )

    /**
      * Set a custom ticker. Use this only for testing purpose
      */
    override def withTicker(ticker: Ticker): RxCache[A] = this.copy(ticker = ticker)

  /**
    * Merge multiple Rx streams into one, emitting values from any source as they arrive.
    */
  case class MergeOp[A](sources: Seq[Rx[A]]) extends Rx[A]:
    override def parents: Seq[RxOps[?]] = sources

  /**
    * FlatMap with at most `parallelism` inner streams subscribed at a time.
    */
  case class ParFlatMapOp[A, B](input: Rx[A], parallelism: Int, f: A => Rx[B]) extends Rx[B]:
    override def parents: Seq[RxOps[?]] = Seq(input)

end Rx
