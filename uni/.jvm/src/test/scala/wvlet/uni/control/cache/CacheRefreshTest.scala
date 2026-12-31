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
package wvlet.uni.control.cache

import wvlet.uni.control.Ticker
import wvlet.uni.test.UniTest

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
  * JVM-only tests for refreshAfterWrite, which loads on a background thread.
  */
class CacheRefreshTest extends UniTest:

  private def awaitValue(cache: LoadingCache[String, String], key: String, value: String): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while cache.get(key) != Some(value) && System.nanoTime() < deadline do
      Thread.sleep(1)
    cache.get(key) shouldBe Some(value)

  test("refreshAfterWrite triggers background refresh") {
    val ticker    = Ticker.manualTicker
    val loadCount = AtomicInteger(0)
    val cache     = Cache
      .newBuilder
      .withRefreshAfterWrite(1, TimeUnit.MINUTES)
      .withTicker(ticker)
      .build((key: String) => s"${key}-v${loadCount.incrementAndGet()}")

    // Initial load
    cache.get("a") shouldBe Some("a-v1")
    loadCount.get shouldBe 1

    // Access before refresh period - should return cached value
    ticker.tick(TimeUnit.SECONDS.toNanos(30))
    cache.get("a") shouldBe Some("a-v1")
    loadCount.get shouldBe 1

    // Advance past refresh period
    ticker.tick(TimeUnit.SECONDS.toNanos(31))

    // Access returns stale value immediately, triggers background refresh
    cache.get("a") shouldBe Some("a-v1")

    awaitValue(cache, "a", "a-v2")
    loadCount.get shouldBe 2
  }

  test("refreshAfterWrite does not duplicate refresh") {
    val ticker  = Ticker.manualTicker
    val loads   = AtomicInteger(0)
    val release = CountDownLatch(1)
    val cache   = Cache
      .newBuilder
      .withRefreshAfterWrite(1, TimeUnit.MINUTES)
      .withTicker(ticker)
      .build { (key: String) =>
        if key == "a" then
          val n = loads.incrementAndGet()
          if n == 2 then
            release.await()
          s"a-v${n}"
        else
          s"${key}-after-${loads.get}"
      }

    cache.get("a") shouldBe Some("a-v1")
    cache.get("b") shouldBe Some("b-after-1")

    // Advance past refresh period
    ticker.tick(TimeUnit.MINUTES.toNanos(2))

    // The refresh can't finish before the last access
    (1 to 3).foreach(_ => cache.get("a") shouldBe Some("a-v1"))
    // Refreshes run in order, so this one runs after every refresh of "a"
    cache.get("b")
    release.countDown()

    awaitValue(cache, "b", "b-after-2")
    cache.get("a") shouldBe Some("a-v2")
  }

end CacheRefreshTest
