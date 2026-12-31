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

import wvlet.uni.test.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CircuitBreakerThreadTest extends UniTest:

  test("only one of several calls at once gets the trial of a circuit that was open") {
    val cb = CircuitBreaker
      .withConsecutiveFailures(1)
      .withDelayAfterMarkedDead(
        Retry.ExponentialBackOff(Retry.RetryPolicyConfig(initialIntervalMillis = 60 * 1000))
      )
      .onStateChange(_ => ())
    cb.halfOpen()

    val n        = 8
    val started  = AtomicInteger(0)
    val rejected = CountDownLatch(n - 1)
    val threads  = (1 to n).map { _ =>
      val t = Thread { () =>
        try
          cb.run {
            started.incrementAndGet()
            // Hold the trial until every other call was rejected
            rejected.await(10, TimeUnit.SECONDS)
            ()
          }
        catch
          case _: CircuitBreakerOpenException =>
            rejected.countDown()
      }
      t.start()
      t
    }
    threads.foreach(_.join())
    started.get() shouldBe 1
    rejected.getCount shouldBe 0L
    cb.state shouldBe CircuitBreaker.CLOSED
  }

end CircuitBreakerThreadTest
