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

import wvlet.uni.control.Retry.MaxRetryException
import wvlet.uni.control.Retry.RetryContext
import wvlet.uni.rx.Rx
import wvlet.uni.rx.Ticker
import wvlet.uni.test.UniTest
import wvlet.uni.test.empty
import wvlet.uni.test.defined

import java.util.concurrent.TimeUnit
import scala.concurrent.TimeoutException

/**
  */
class RetryTest extends UniTest:

  test("support backoff retry") {
    var count = 0

    val r = Retry.withBackOff(maxRetry = 3).noRetryLogging

    val e = r.run {
      count += 1
      trace("hello retry")
      if count < 3 then
        throw new IllegalStateException("retry test")
      else
        "success"
    }

    e shouldBe "success"
    count shouldBe 3
  }

  test("support bounded backoff retry") {
    val maxWait = 50000
    var r       =
      Retry
        .withBoundedBackoff(initialIntervalMillis = 1000, maxTotalWaitMillis = maxWait)
        .noRetryLogging

    r = r.init()
    var waitTotal = 0
    while r.canContinue do
      waitTotal += r.nextWaitMillis
      r = r.nextRetry(new IllegalStateException())
    waitTotal <= maxWait shouldBe true
  }

  test("support jitter retry") {
    var count = 0

    val r = Retry
      .withJitter(maxRetry = 3)
      .noRetryLogging
      .run {
        count += 1
        trace("hello retry")
        if count < 2 then
          throw new IllegalStateException("retry test")
        else
          "success"
      }

    r shouldBe "success"
    count shouldBe 2
  }

  test("throw max retry exception") {
    val e = intercept[MaxRetryException] {
      Retry
        .withBackOff(maxRetry = 3)
        .noRetryLogging
        .retryOn { case e: IllegalStateException =>
          trace(e.getMessage)
          ResultClass.retryableFailure(e)
        }
        .run {
          trace("hello retry")
          throw new IllegalStateException("retry test")
        }
    }

    e.retryContext.maxRetry shouldBe 3
    e.retryContext.retryCount shouldBe 3
    e.retryContext.lastError.getClass shouldBe classOf[IllegalStateException]
  }

  test("change retry wait strategy") {
    val r = Retry.withJitter().withBackOff(initialIntervalMillis = 3)

    r.retryWaitStrategy.retryPolicyConfig.initialIntervalMillis shouldBe 3

    val j = r.withJitter(initialIntervalMillis = 20)
    j.retryWaitStrategy.retryPolicyConfig.initialIntervalMillis shouldBe 20

    val m = j.withMaxRetry(100)
    m.maxRetry shouldBe 100
  }

  test("pass the execution context") {
    val r = Retry.withBackOff(initialIntervalMillis = 0)

    var count   = 0
    var checked = false
    r.beforeRetry { (ctx: RetryContext) =>
        ctx.context shouldBe Some("hello world")
        checked = true
      }
      .runWithContext("hello world") {
        if count == 0 then
          count += 1
          throw new Exception()
      }

    count shouldBe 1
    checked shouldBe true
  }

  test("add extra wait") {
    var checked = 0
    intercept[MaxRetryException] {
      Retry
        .withBackOff(initialIntervalMillis = 10)
        .withMaxRetry(2)
        .withErrorClassifier { case e: TimeoutException =>
          ResultClass.retryableFailure(e).withExtraWaitMillis(100)
        }
        .beforeRetry { (ctx: RetryContext) =>
          debug(s"${ctx.retryCount} ${ctx.nextWaitMillis}")
          ctx.nextWaitMillis shouldBe 10 + 100
          checked += 1
        }
        .run {
          throw new TimeoutException()
        }
    }
    checked shouldBe 1
  }

  test("add extra wait factor") {
    var checked = 0
    intercept[MaxRetryException] {
      Retry
        .withBackOff(initialIntervalMillis = 10)
        .withMaxRetry(2)
        .withErrorClassifier { case e: TimeoutException =>
          ResultClass.retryableFailure(e).withExtraWaitFactor(0.2)
        }
        .beforeRetry { (ctx: RetryContext) =>
          debug(s"${ctx.retryCount} ${ctx.nextWaitMillis}")
          ctx.nextWaitMillis shouldBe 10 + 2
          checked += 1
        }
        .run {
          throw new TimeoutException()
        }
    }
    checked shouldBe 1
  }

  test("run the beforeRetry action only when a retry follows") {
    val attempts = List.newBuilder[Int]
    val retry    = Retry
      .withBackOff(maxRetry = 3, initialIntervalMillis = 1)
      .beforeRetry(ctx => attempts += ctx.retryCount)
    intercept[MaxRetryException] {
      retry.run(throw IllegalStateException("fail"))
    }
    attempts.result() shouldBe List(1, 2)
    attempts.clear()
    retry
      .runAsyncWithContext("async")(Rx.exception(IllegalStateException("fail")))
      .map[Unit](_ => fail("The last failure should be thrown"))
      .recover { case _: MaxRetryException =>
        attempts.result() shouldBe List(1, 2)
      }
  }

  // A long backoff that a test must never wait for
  private val longBackoffMillis = 10000

  private def elapsedMillisSince(startNanos: Long): Long =
    (System.nanoTime() - startNanos) / 1000000

  private def alwaysRetryable(maxRetry: Int, initialIntervalMillis: Int): RetryContext = Retry
    .withBackOff(
      maxRetry = maxRetry,
      initialIntervalMillis = initialIntervalMillis,
      multiplier = 1.0
    )
    .noRetryLogging
    .retryOn { case e: IllegalStateException =>
      ResultClass.retryableFailure(e)
    }

  test("fail without waiting the backoff when no retry is allowed") {
    var count = 0
    val start = System.nanoTime()
    val e     = intercept[MaxRetryException] {
      alwaysRetryable(maxRetry = 0, initialIntervalMillis = longBackoffMillis).run {
        count += 1
        throw IllegalStateException("retry test")
      }
    }
    (elapsedMillisSince(start) < longBackoffMillis / 2) shouldBe true
    count shouldBe 1
    e.retryContext.maxRetry shouldBe 0
    e.retryContext.retryCount shouldBe 1
    e.retryContext.lastError shouldMatch { case _: IllegalStateException =>
    }
  }

  test("wait the backoff between retries") {
    var count = 0
    val start = System.nanoTime()
    intercept[MaxRetryException] {
      alwaysRetryable(maxRetry = 3, initialIntervalMillis = 50).run {
        count += 1
        throw IllegalStateException("retry test")
      }
    }
    count shouldBe 3
    // Scala.js has no blocking sleep, so the sync path cannot wait there
    if !isScalaJS then
      (elapsedMillisSince(start) >= 90) shouldBe true
  }

  test("fail an async call without waiting the backoff when no retry is allowed") {
    var count = 0
    val start = System.nanoTime()
    alwaysRetryable(maxRetry = 0, initialIntervalMillis = longBackoffMillis)
      .runAsyncWithContext(()) {
        count += 1
        Rx.exception[String](IllegalStateException("retry test"))
      }
      .map(_ => fail("should not succeed"))
      .recover { case e: MaxRetryException =>
        (elapsedMillisSince(start) < longBackoffMillis / 2) shouldBe true
        count shouldBe 1
        e.retryContext.maxRetry shouldBe 0
        e.retryContext.retryCount shouldBe 1
        e.retryContext.lastError shouldMatch { case _: IllegalStateException =>
        }
      }
  }

  test("retry an async call N times with the backoff") {
    var count = 0
    val start = System.nanoTime()
    alwaysRetryable(maxRetry = 3, initialIntervalMillis = 50)
      .runAsyncWithContext(()) {
        count += 1
        Rx.exception[String](IllegalStateException("retry test"))
      }
      .map(_ => fail("should not succeed"))
      .recover { case e: MaxRetryException =>
        count shouldBe 3
        e.retryContext.retryCount shouldBe 3
        (elapsedMillisSince(start) >= 90) shouldBe true
      }
  }

  // Each call of a time-limited retry takes this long on the manual clock
  private val callMillis = 1000

  private def timeLimited(retry: RetryContext): (RetryContext, () => Nothing) =
    val ticker = Ticker.manualTicker
    (
      retry.noRetryLogging.withTicker(ticker),
      () =>
        ticker.advance(callMillis, TimeUnit.MILLISECONDS)
        throw IllegalStateException("retry test")
    )

  private val noWait = Retry.withBackOff(initialIntervalMillis = 0)

  test("retry until the time limit instead of the default max retry") {
    val (retry, call) = timeLimited(noWait.withMaxElapsedMillis(10000))
    // The second run checks that each run has its own time limit
    for _ <- 1 to 2 do
      val e = intercept[MaxRetryException](retry.run(call()))
      e.retryContext.retryCount shouldBe 10
      e.retryContext.elapsedMillis shouldBe 10000
      e.getMessage shouldContain "time limit of 10.00 sec after 10 calls in 10.00 sec"
      e.getMessage shouldContain "retry test"
  }

  test("succeed within the time limit") {
    var count         = 0
    val (retry, call) = timeLimited(Retry.withJitter(initialIntervalMillis = 0))
    retry
      .withMaxElapsedMillis(3600000)
      .run {
        count += 1
        if count < 100 then
          call()
        else
          "success"
      } shouldBe "success"
  }

  test("stop at the max retry when it comes before the time limit") {
    val (retry, call) = timeLimited(noWait.withMaxElapsedMillis(10000).withMaxRetry(3))
    val e             = intercept[MaxRetryException](retry.run(call()))
    e.retryContext.retryCount shouldBe 3
    e.getMessage shouldContain "max retry count 3/3"
  }

  test("replace the max retry set before the time limit") {
    for retry <- List(noWait.withMaxRetry(3), noWait.noRetry) do
      val (limited, call) = timeLimited(retry.withMaxElapsedMillis(10000))
      intercept[MaxRetryException](limited.run(call())).retryContext.retryCount shouldBe 10
  }

  test("don't retry with noRetry after the time limit") {
    val (retry, call) = timeLimited(noWait.withMaxElapsedMillis(10000).noRetry)
    intercept[MaxRetryException](retry.run(call())).retryContext.retryCount shouldBe 1
  }

  test("keep a max retry without a time limit") {
    noWait.withMaxElapsedMillis(10000).noMaxElapsedMillis.maxRetry shouldBe 3
    noWait.withMaxElapsedMillis(10000).withMaxRetry(5).noMaxElapsedMillis.maxRetry shouldBe 5
  }

  test("reject a negative time limit") {
    intercept[IllegalArgumentException] {
      noWait.withMaxElapsedMillis(-1)
    }
  }

  test("fail without a wait that would reach the time limit") {
    var retried       = false
    val start         = System.nanoTime()
    val (retry, call) = timeLimited(
      Retry
        .withBackOff(initialIntervalMillis = longBackoffMillis)
        .withMaxElapsedMillis(longBackoffMillis)
    )
    val e = intercept[MaxRetryException] {
      retry.beforeRetry(_ => retried = true).run(call())
    }
    e.retryContext.retryCount shouldBe 1
    retried shouldBe false
    (elapsedMillisSince(start) < longBackoffMillis / 2) shouldBe true
  }

  test("count the time of the beforeRetry action") {
    val ticker = Ticker.manualTicker
    val e      = intercept[MaxRetryException] {
      noWait
        .withMaxElapsedMillis(10000)
        .withTicker(ticker)
        .beforeRetry(_ => ticker.advance(5000, TimeUnit.MILLISECONDS))
        .run(throw IllegalStateException("retry test"))
    }
    e.retryContext.retryCount shouldBe 2
    e.retryContext.elapsedMillis shouldBe 10000
  }

  test("start the time limit of an async call when the Rx runs") {
    val ticker = Ticker.manualTicker
    val rx     =
      noWait
        .withMaxElapsedMillis(10000)
        .noRetryLogging
        .withTicker(ticker)
        .runAsyncWithContext(()) {
          ticker.advance(callMillis, TimeUnit.MILLISECONDS)
          Rx.exception[String](IllegalStateException("retry test"))
        }
    // The time before the run doesn't count
    ticker.advance(1, TimeUnit.HOURS)
    rx.map(_ => fail("should not succeed"))
      .recover { case e: MaxRetryException =>
        e.retryContext.retryCount shouldBe 10
        e.retryContext.elapsedMillis shouldBe 10000
      }
  }

end RetryTest
