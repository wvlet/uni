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
package wvlet.uni.control

import wvlet.uni.control.ResultClass.Failed
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx
import wvlet.uni.rx.Ticker
import wvlet.uni.util.ThreadUtil

import java.util.concurrent.TimeUnit
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Failure
import scala.util.Random
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

/**
  * Retry logic implementation helper
  */
object Retry extends LogSupport:
  def retryableFailure(e: Throwable)    = Failed(isRetryable = true, e)
  def nonRetryableFailure(e: Throwable) = Failed(isRetryable = false, e)

  private val defaultMaxRetry = 3

  // The default of the maxRetry parameters. It tells an omitted limit from an explicit 3, since only
  // the omitted one gives way to withMaxElapsedMillis
  private val unspecifiedMaxRetry = Int.MinValue

  def withBackOff(
      maxRetry: Int = unspecifiedMaxRetry,
      initialIntervalMillis: Int = 100,
      maxIntervalMillis: Int = 15000,
      multiplier: Double = 1.5
  ): RetryContext = newRetryContext(maxRetry).withBackOff(
    initialIntervalMillis,
    maxIntervalMillis,
    multiplier
  )

  def withBoundedBackoff(
      initialIntervalMillis: Int = 100,
      maxTotalWaitMillis: Int = 180000,
      multiplier: Double = 1.5
  ): RetryContext =
    require(initialIntervalMillis > 0, s"initialWaitMillis must be > 0: ${initialIntervalMillis}")

    // S = totalWaitMillis = w * r^0 + w * r^1 + w * r^2 + ...  + w * r^n
    // S = w * (1-r^n) / (1-r)
    // r^n = 1 - S * (1-r)/w
    // n * log(r) = log(1 - S * (1-r) / w)
    val N =
      math.log(1 - (maxTotalWaitMillis * (1 - multiplier) / initialIntervalMillis)) /
        math.log(multiplier)

    def total(n: Int) = initialIntervalMillis * (1 - math.pow(multiplier, n)) / (1 - multiplier)

    var maxRetry = N.ceil.toInt
    while maxRetry > 0 && total(maxRetry) > maxTotalWaitMillis do
      maxRetry -= 1
    var maxIntervalMillis = initialIntervalMillis * math.pow(multiplier, N).toInt
    withBackOff(
      maxRetry = maxRetry.max(0),
      initialIntervalMillis = initialIntervalMillis,
      maxIntervalMillis = maxIntervalMillis,
      multiplier = multiplier
    )

  def withJitter(
      maxRetry: Int = unspecifiedMaxRetry,
      initialIntervalMillis: Int = 100,
      maxIntervalMillis: Int = 15000,
      multiplier: Double = 1.5
  ): RetryContext = newRetryContext(maxRetry).withJitter(
    initialIntervalMillis,
    maxIntervalMillis,
    multiplier
  )

  private def newRetryContext(maxRetry: Int): RetryContext =
    if maxRetry == unspecifiedMaxRetry then
      defaultRetryContext
    else
      defaultRetryContext.withMaxRetry(maxRetry)

  private val defaultRetryContext: RetryContext =
    val retryConfig = RetryPolicyConfig()
    RetryContext(
      context = None,
      lastError = NOT_STARTED,
      retryCount = 0,
      maxRetry = defaultMaxRetry,
      retryWaitStrategy = new Jitter(retryConfig),
      nextWaitMillis = retryConfig.initialIntervalMillis,
      baseWaitMillis = retryConfig.initialIntervalMillis,
      extraWaitMillis = 0
    )

  /**
    * Thrown when no retry is left, because of the max retry count or the time limit
    */
  case class MaxRetryException(retryContext: RetryContext)
      extends Exception(
        s"${retryContext.giveUpReason}: ${ErrorMessage.of(retryContext.lastError)}",
        retryContext.lastError
      )

  // Throw this to force retry the execution
  case class RetryableFailure(e: Throwable) extends Exception(e)

  case object NOT_STARTED extends Exception("Code is not executed")

  private def REPORT_RETRY_COUNT: RetryContext => Unit =
    (ctx: RetryContext) =>
      warn(
        f"[${ctx.progress}] Execution failed: ${ErrorMessage.of(ctx.lastError)}. Retrying in ${ctx
            .nextWaitMillis / 1000.0}%.2f sec."
      )

  private def RETHROW_ALL: Throwable => ResultClass.Failed = (e: Throwable) => throw e

  private[control] val noExtraWait = ExtraWait()

  case class ExtraWait(maxExtraWaitMillis: Int = 0, factor: Double = 0.0):
    require(maxExtraWaitMillis >= 0)
    require(factor >= 0)

    def hasNoWait: Boolean = maxExtraWaitMillis == 0 && factor == 0.0

    // Compute the extra wait millis based on the next wait millis
    def extraWaitMillis(nextWaitMillis: Int): Int =
      if maxExtraWaitMillis == 0 then
        if factor == 0.0 then
          0
        else
          (nextWaitMillis * factor).toInt
      else if factor == 0.0 then
        maxExtraWaitMillis
      else
        (nextWaitMillis * factor).toInt.min(maxExtraWaitMillis)

  case class RetryContext(
      context: Option[Any],
      lastError: Throwable,
      retryCount: Int,
      maxRetry: Int,
      retryWaitStrategy: RetryPolicy,
      nextWaitMillis: Int,
      baseWaitMillis: Int,
      extraWaitMillis: Int,
      resultClassifier: Any => ResultClass = ResultClass.ALWAYS_SUCCEED,
      errorClassifier: Throwable => ResultClass.Failed = ResultClass.ALWAYS_RETRY,
      beforeRetryAction: RetryContext => Any = REPORT_RETRY_COUNT,
      maxElapsedMillis: Option[Long] = None,
      // Time from the start of the run to the last failure
      elapsedMillis: Long = 0,
      ticker: Ticker = Ticker.systemTicker,
      private val startNanos: Option[Long] = None,
      private val isMaxRetrySpecified: Boolean = false
  ):
    def init(context: Option[Any] = None): RetryContext = this.copy(
      context = context,
      lastError = NOT_STARTED,
      retryCount = 0,
      nextWaitMillis = retryWaitStrategy.retryPolicyConfig.initialIntervalMillis,
      baseWaitMillis = retryWaitStrategy.retryPolicyConfig.initialIntervalMillis,
      extraWaitMillis = 0,
      elapsedMillis = 0,
      startNanos = Some(ticker.currentNanos)
    )

    def canContinue: Boolean = retryCount < maxRetry && !isOutOfTime

    // The first call always runs, so the time limit matters only after a failure
    private def isOutOfTime: Boolean =
      retryCount > 0 && maxElapsedMillis.exists(elapsedMillis + nextWaitMillis >= _)

    private def updateElapsed: RetryContext = this.copy(elapsedMillis =
      startNanos.fold(0L)(start => TimeUnit.NANOSECONDS.toMillis(ticker.currentNanos - start))
    )

    private def hasNoMaxRetry: Boolean = maxRetry == Int.MaxValue

    private[control] def progress: String =
      val count =
        if hasNoMaxRetry then
          s"${retryCount}"
        else
          s"${retryCount}/${maxRetry}"
      maxElapsedMillis.fold(count)(limit =>
        f"${count}, ${elapsedMillis / 1000.0}%.2f/${limit / 1000.0}%.2f sec"
      )

    private[uni] def giveUpReason: String =
      maxElapsedMillis match
        case Some(limit) if retryCount < maxRetry =>
          f"Reached the retry time limit of ${limit /
              1000.0}%.2f sec after ${retryCount} calls in ${elapsedMillis / 1000.0}%.2f sec"
        case _ =>
          s"Reached the max retry count ${retryCount}/${maxRetry}"

    /**
      * Update the retry context, including retry count, last error, next wait time, etc., and run
      * the `beforeRetry` action if another attempt is allowed.
      *
      * @param retryReason
      * @return
      *   the next retry context
      */
    def nextRetry(retryReason: Throwable): RetryContext =
      val nextRetryCtx =
        this
          .copy(
            lastError = retryReason,
            retryCount = retryCount + 1,
            nextWaitMillis = retryWaitStrategy.nextWait(baseWaitMillis) + extraWaitMillis,
            baseWaitMillis = retryWaitStrategy.updateBaseWait(baseWaitMillis),
            extraWaitMillis = 0
          )
          .updateElapsed
      if nextRetryCtx.canContinue then
        beforeRetryAction(nextRetryCtx)
        // The action may have taken long, such as an additional sleep
        nextRetryCtx.updateElapsed
      else
        nextRetryCtx

    def withExtraWait(extraWait: ExtraWait): RetryContext =
      if extraWait.hasNoWait && this.extraWaitMillis == 0 then
        this
      else
        this.copy(extraWaitMillis = extraWait.extraWaitMillis(nextWaitMillis))

    def withRetryWaitStrategy(newRetryWaitStrategy: RetryPolicy): RetryContext = this.copy(
      retryWaitStrategy = newRetryWaitStrategy
    )

    /** Set how many times to run the code, the first attempt included */
    def withMaxRetry(newMaxRetry: Int): RetryContext = this.copy(
      maxRetry = newMaxRetry,
      isMaxRetrySpecified = true
    )

    def noRetry: RetryContext = withMaxRetry(0)

    /**
      * Retry until the given time has passed since the start of each run. No retry starts when its
      * wait would reach the limit, but a call that is already running is not interrupted.
      *
      * The default limit of 3 calls no longer applies. If `maxRetry` is set too, the run ends at
      * whichever limit comes first.
      *
      * On Scala.js, use this with [[runAsyncWithContext]], because [[run]] can't wait between calls
      * there.
      */
    def withMaxElapsedMillis(newMaxElapsedMillis: Long): RetryContext =
      require(newMaxElapsedMillis >= 0, s"maxElapsedMillis must be >= 0: ${newMaxElapsedMillis}")
      this.copy(
        maxElapsedMillis = Some(newMaxElapsedMillis),
        maxRetry =
          if isMaxRetrySpecified then
            maxRetry
          else
            Int.MaxValue
      )

    /**
      * Remove the time limit, and go back to the default limit of 3 calls unless `maxRetry` is set
      */
    def noMaxElapsedMillis: RetryContext = this.copy(
      maxElapsedMillis = None,
      maxRetry =
        if isMaxRetrySpecified then
          maxRetry
        else
          defaultMaxRetry
    )

    /** Set the clock that measures the elapsed time. Use a ManualTicker for testing */
    def withTicker(newTicker: Ticker): RetryContext = this.copy(ticker = newTicker)

    def withBackOff(
        initialIntervalMillis: Int = 100,
        maxIntervalMillis: Int = 15000,
        multiplier: Double = 1.5
    ): RetryContext =
      val config = RetryPolicyConfig(initialIntervalMillis, maxIntervalMillis, multiplier)
      this.copy(retryWaitStrategy = new ExponentialBackOff(config))

    def withJitter(
        initialIntervalMillis: Int = 100,
        maxIntervalMillis: Int = 15000,
        multiplier: Double = 1.5
    ): RetryContext =
      val config = RetryPolicyConfig(initialIntervalMillis, maxIntervalMillis, multiplier)
      this.copy(retryWaitStrategy = new Jitter(config))

    def withResultClassifier[U](newResultClassifier: U => ResultClass): RetryContext = this.copy(
      resultClassifier = newResultClassifier.asInstanceOf[Any => ResultClass]
    )

    /**
      * Set a detailed error handler upon Exception. If the given exception is not retryable, just
      * rethrow the exception. Otherwise, consume the exception.
      */
    def withErrorClassifier(errorClassifier: Throwable => ResultClass.Failed): RetryContext = this
      .copy(errorClassifier = errorClassifier)

    /**
      * Run `handler` after a failure that will be retried, before the wait. It replaces the default
      * action, which logs a warning. It doesn't run after the last failure, which `run` throws as a
      * [[MaxRetryException]]. With a time limit, no retry follows if the handler itself uses up the
      * remaining time.
      */
    def beforeRetry[U](handler: RetryContext => U): RetryContext = this.copy(beforeRetryAction =
      handler
    )

    /**
      * Clear the default beforeRetry action
      */
    def noRetryLogging: RetryContext = this.copy(beforeRetryAction = (x: RetryContext) => ())

    /**
      * Add a partial function that accepts exceptions that need to be retried.
      *
      * @param errorClassifier
      * @return
      */
    def retryOn(errorClassifier: PartialFunction[Throwable, ResultClass.Failed]): RetryContext =
      this.copy(errorClassifier = (e: Throwable) => errorClassifier.applyOrElse(e, RETHROW_ALL))

    def run[A](body: => A): A = runInternal(None)(body)

    def runWithContext[A](
        context: Any,
        circuitBreaker: CircuitBreaker = CircuitBreaker.alwaysClosed
    )(body: => A): A = runInternal(Option(context), circuitBreaker)(body)

    private def classifyResult[A](result: A): ResultClass =
      try
        result match
          case Success(x) =>
            // Test whether the code block execution is succeeded or failed
            resultClassifier(x)
          case Failure(RetryableFailure(e)) =>
            ResultClass.retryableFailure(e)
          case Failure(e) =>
            errorClassifier(e)
      catch
        // retryOn rethrows the errors it doesn't cover
        case NonFatal(e) =>
          ResultClass.nonRetryableFailure(e)

    /**
      * Classify the result of a call, and report it to the circuit breaker
      */
    private def classifyCall[A](
        circuitBreaker: CircuitBreaker,
        connection: Try[Unit],
        result: Try[A]
    ): ResultClass =
      val resultClass = classifyResult(result)
      // A call that the circuit breaker rejected says nothing about the service
      if connection.isSuccess then
        resultClass match
          case ResultClass.Failed(true, cause, _) =>
            circuitBreaker.recordFailure(cause)
          case _ =>
            // A non-retryable failure is a response of a live service
            circuitBreaker.recordSuccess()
      resultClass

    protected def runInternal[A](
        context: Option[Any],
        circuitBreaker: CircuitBreaker = CircuitBreaker.alwaysClosed
    )(body: => A): A =
      var result: Option[A]          = None
      var retryContext: RetryContext = init(context)

      var isFirst: Boolean = true

      while isFirst || (result.isEmpty && retryContext.canContinue) do
        isFirst = false

        val connection  = Try(circuitBreaker.verifyConnection())
        val ret         = connection.flatMap(_ => Try(body))
        val resultClass = classifyCall(circuitBreaker, connection, ret)
        resultClass match
          case ResultClass.Succeeded =>
            // OK. Exit the loop
            result = Some(ret.get)
          case ResultClass.Failed(isRetryable, cause, extraWait) if isRetryable =>
            // Retryable error
            retryContext = retryContext.withExtraWait(extraWait).nextRetry(cause)
            // Wait until the next retry, but only when another attempt will follow
            if retryContext.canContinue then
              ThreadUtil.sleep(retryContext.nextWaitMillis)
          case ResultClass.Failed(_, cause, _) =>
            // Non-retryable error. Exit the loop by throwing the exception
            throw cause
      end while

      result match
        case Some(a) =>
          a
        case None =>
          throw MaxRetryException(retryContext)

    end runInternal

    def runAsyncWithContext[A](
        context: Any,
        circuitBreaker: CircuitBreaker = CircuitBreaker.alwaysClosed
    )(body: => Rx[A]): Rx[A] =
      def loop(retryContext: RetryContext): Rx[A] = Rx
        .single(Try(circuitBreaker.verifyConnection()))
        .flatMap(connection => attempt(retryContext, connection))

      def attempt(retryContext: RetryContext, connection: Try[Unit]): Rx[A] = Rx
        .fromTry(connection)
        .flatMap(_ => body)
        .transformRx { (ret: Try[A]) =>
          val resultClass = classifyCall(circuitBreaker, connection, ret)
          resultClass match
            case ResultClass.Succeeded =>
              // Exit the loop
              Rx.fromTry(ret)
            case ResultClass.Failed(isRetryable, cause, extraWait) if isRetryable =>
              // Retryable error
              val nextRetry = retryContext.withExtraWait(extraWait).nextRetry(cause)
              if nextRetry.canContinue then
                // Add retry wait
                Rx.delay(nextRetry.nextWaitMillis, TimeUnit.MILLISECONDS)
                  .flatMap(_ => loop(nextRetry))
              else
                // No retry is left, so fail now instead of waiting for a retry that never runs
                Rx.exception(MaxRetryException(nextRetry))
            case ResultClass.Failed(_, cause, _) =>
              // Non-retryable error. Exit the loop with the exception
              Rx.exception(cause)
        }
      end attempt

      // Start the clock when the Rx runs, not when it is created
      Rx.single(init(Option(context))).flatMap(loop)

    end runAsyncWithContext

  end RetryContext

  case class RetryPolicyConfig(
      initialIntervalMillis: Int = 100,
      maxIntervalMillis: Int = 15000,
      multiplier: Double = 1.5
  ):
    require(initialIntervalMillis >= 0)
    require(maxIntervalMillis >= 0)
    require(multiplier >= 0)

  trait RetryPolicy:
    def retryPolicyConfig: RetryPolicyConfig
    def updateBaseWait(waitMillis: Int): Int = math
      .round(waitMillis * retryPolicyConfig.multiplier)
      .toInt
      .min(retryPolicyConfig.maxIntervalMillis)

    def nextWait(baseWaitMillis: Int): Int

  class ExponentialBackOff(val retryPolicyConfig: RetryPolicyConfig) extends RetryPolicy:
    override def nextWait(baseWaitMillis: Int): Int = baseWaitMillis

  class Jitter(val retryPolicyConfig: RetryPolicyConfig, rand: Random = new Random())
      extends RetryPolicy:
    override def nextWait(baseWaitMillis: Int): Int = (baseWaitMillis.toDouble * rand.nextDouble())
      .round
      .toInt

end Retry
