package wvlet.uni.control

import wvlet.uni.rx.{OnFailure, Rx, RxRunner}
import wvlet.uni.test.*
import java.util.concurrent.TimeoutException

class CircuitBreakerTest extends UniTest:

  test("support changing states") {
    val cb = CircuitBreaker.default.onStateChange(_ => ())
    cb.state shouldBe CircuitBreaker.CLOSED
    cb.isConnected shouldBe true

    cb.open()
    cb.state shouldBe CircuitBreaker.OPEN
    cb.isConnected shouldBe false

    cb.halfOpen()
    cb.state shouldBe CircuitBreaker.HALF_OPEN
    cb.isConnected shouldBe true

    cb.close()
    cb.state shouldBe CircuitBreaker.CLOSED
    cb.isConnected shouldBe true
  }

  test("support standalone usage") {
    val cb = CircuitBreaker.default.onStateChange(_ => ())

    cb.verifyConnection()
    try
      cb.recordSuccess()
    catch
      case e: Throwable =>
        cb.recordFailure(e)

    // Capture the open exception
    intercept[CircuitBreakerOpenException] {
      cb.open()
      cb.verifyConnection()
    }
  }

  test("support failure threshold") {
    val cb = CircuitBreaker.withFailureThreshold(2, 5).onStateChange(_ => ())
    val e  = new TimeoutException()
    cb.isConnected shouldBe true

    // 0/0
    cb.recordSuccess()
    cb.isConnected shouldBe true

    // 0/1
    cb.recordSuccess()
    cb.isConnected shouldBe true

    // 1/2
    cb.recordFailure(e)
    cb.isConnected shouldBe true

    // 2/3
    cb.recordFailure(e)
    cb.isConnected shouldBe true

    // 2/4
    cb.recordSuccess()
    cb.isConnected shouldBe false

    // 2/5 -> open the circuit breaker
    cb.recordSuccess()
    cb.isConnected shouldBe false

    // 2/5
    cb.recordSuccess()
    cb.isConnected shouldBe false

    // 2/5
    cb.recordSuccess()
    cb.isConnected shouldBe true

    // 1/5
    cb.recordSuccess()
    cb.isConnected shouldBe true
  }

  test("support consecutive failure health checker") {
    val cb = CircuitBreaker.withConsecutiveFailures(2).onStateChange(_ => ())
    val e  = new TimeoutException()
    cb.isConnected shouldBe true

    // 1/1
    cb.recordSuccess()
    cb.isConnected shouldBe true

    // 1/2
    cb.recordFailure(e)
    cb.isConnected shouldBe true

    // 1/3
    cb.recordFailure(e)
    cb.isConnected shouldBe false

    // Force probing
    cb.halfOpen()

    // 1/4
    cb.recordSuccess()
    cb.isConnected shouldBe true
  }

  test("run code with circuit") {
    val cb = CircuitBreaker.withFailureThreshold(1, 2).onStateChange(_ => ())

    cb.run {}

    intercept[TimeoutException] {
      cb.run[Any] {
        throw new TimeoutException()
      }
    }

    intercept[CircuitBreakerOpenException] {
      cb.run {}
    }
  }

  private def quiet(cb: CircuitBreaker): CircuitBreaker = cb.onStateChange(_ => ())

  test("half-open lets one trial call through") {
    val cb = quiet(CircuitBreaker.withConsecutiveFailures(1))
    cb.halfOpen()
    var others = 0
    cb.run {
      cb.isConnected shouldBe false
      intercept[CircuitBreakerOpenException] {
        cb.run(others += 1)
      }
      // A copy shares the state
      intercept[CircuitBreakerOpenException] {
        cb.withName("copy").run(others += 1)
      }
      cb.state shouldBe CircuitBreaker.HALF_OPEN
    }
    others shouldBe 0
    cb.state shouldBe CircuitBreaker.CLOSED
    cb.run(others += 1)
    others shouldBe 1
  }

  test("a failed trial opens the circuit, and the next half-open state has a new trial") {
    val cb = quiet(CircuitBreaker.withConsecutiveFailures(1))
    cb.halfOpen()
    intercept[TimeoutException] {
      cb.run[Any](throw TimeoutException())
    }
    cb.state shouldBe CircuitBreaker.OPEN
    cb.halfOpen()
    cb.run(1) shouldBe 1
    cb.state shouldBe CircuitBreaker.CLOSED
  }

  test("trial calls run one after another until the recovery policy is satisfied") {
    val cb = quiet(
      CircuitBreaker
        .withConsecutiveFailures(1)
        .withRecoveryPolicy(CircuitBreakerRecoveryPolicy.recoverAfterConsecutiveSuccesses(2))
    )
    cb.halfOpen()
    cb.run(1) shouldBe 1
    cb.state shouldBe CircuitBreaker.HALF_OPEN
    cb.run(2) shouldBe 2
    cb.state shouldBe CircuitBreaker.CLOSED
  }

  test("a trial that never reports a result doesn't block later ones forever") {
    def breaker(intervalMillis: Int): CircuitBreaker = quiet(
      CircuitBreaker
        .withConsecutiveFailures(1)
        .withDelayAfterMarkedDead(
          Retry.ExponentialBackOff(Retry.RetryPolicyConfig(initialIntervalMillis = intervalMillis))
        )
    )
    val slow = breaker(3600 * 1000)
    slow.halfOpen()
    slow.verifyConnection()
    intercept[CircuitBreakerOpenException] {
      slow.verifyConnection()
    }

    val fast = breaker(0)
    fast.halfOpen()
    fast.verifyConnection()
    fast.verifyConnection()
  }

  test("a call that Retry could not start is not recorded as a result") {
    val cb = quiet(CircuitBreaker.withConsecutiveFailures(1))
    cb.halfOpen()
    var ran       = 0
    val retry     = Retry.withBackOff(maxRetry = 1, initialIntervalMillis = 1).noRetryLogging
    val rejectAll = retry.retryOn { case e =>
      ResultClass.nonRetryableFailure(e)
    }
    cb.run {
      intercept[CircuitBreakerOpenException] {
        rejectAll.runWithContext("sync", cb)(ran += 1)
      }
      intercept[Retry.MaxRetryException] {
        retry.runWithContext("sync", cb)(ran += 1)
      }
      var error: Option[Throwable] = None
      RxRunner.run(rejectAll.runAsyncWithContext("async", cb)(Rx.single(ran += 1))) {
        case OnFailure(e) =>
          error = Some(e)
        case _ =>
      }
      error shouldMatch { case Some(_: CircuitBreakerOpenException) =>
      }
      cb.state shouldBe CircuitBreaker.HALF_OPEN
    }
    ran shouldBe 0
    cb.state shouldBe CircuitBreaker.CLOSED
  }

  test("a trial whose result can't be classified still reports a result") {
    val cb    = quiet(CircuitBreaker.withConsecutiveFailures(1))
    val retry = Retry
      .withBackOff(maxRetry = 1, initialIntervalMillis = 1)
      .noRetryLogging
      .retryOn { case e: TimeoutException =>
        ResultClass.retryableFailure(e)
      }
    // An error that retryOn doesn't cover is thrown at once, as a response of a live service
    cb.halfOpen()
    intercept[IllegalStateException] {
      retry.runWithContext("sync", cb)(throw IllegalStateException("bad"))
    }
    cb.state shouldBe CircuitBreaker.CLOSED

    cb.halfOpen()
    var error: Option[Throwable] = None
    RxRunner.run(
      retry.runAsyncWithContext("async", cb)(Rx.exception[Int](IllegalStateException("bad")))
    ) {
      case OnFailure(e) =>
        error = Some(e)
      case _ =>
    }
    error shouldMatch { case Some(_: IllegalStateException) =>
    }
    cb.state shouldBe CircuitBreaker.CLOSED

    val broken = cb.withResultClassifier(_ => throw IllegalStateException("bad classifier"))
    broken.halfOpen()
    intercept[IllegalStateException] {
      broken.run(1)
    }
    broken.state shouldBe CircuitBreaker.OPEN
  }

  test("disable circuit breaker") {
    val cb = CircuitBreaker.alwaysClosed
    val e  = new TimeoutException()
    for i <- 0 to 10 do
      cb.recordFailure(e)
      cb.isConnected shouldBe true
  }

end CircuitBreakerTest
