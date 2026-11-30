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

import wvlet.uni.test.UniTest

import java.util.concurrent.TimeUnit

class CancelledTimerTest extends UniTest:

  test("the Rx timer pool drops a cancelled task at once") {
    // Other tests share this pool, so look for this task only
    val pool                    = compat.scheduledThreadManager
    val before                  = pool.getQueue.toArray.toSet
    val c                       = compat.scheduleOnce(TimeUnit.DAYS.toMillis(1))(())
    def added                   = pool.getQueue.toArray.toSet -- before
    def isLong(t: Any): Boolean =
      t match
        case d: java.util.concurrent.Delayed =>
          d.getDelay(TimeUnit.HOURS) >= 22
        case _ =>
          false
    added.count(isLong) shouldBe 1
    c.cancel
    added.count(isLong) shouldBe 0
  }

  for (name, newScheduler) <- Seq[(String, () => RxScheduler)](
      "parallel" -> (() => schedulerCompat.createScheduler(1)),
      "blocking" -> (() => schedulerCompat.platformThreadBlockingScheduler())
    )
  do
    test(s"the ${name} scheduler drops a cancelled task at once") {
      val s        = newScheduler()
      val once     = s.schedule(1, TimeUnit.DAYS)(())
      val periodic = s.scheduleAtFixedRate(1, 1, TimeUnit.DAYS)(())
      schedulerCompat.queuedTimers(s) shouldBe 2
      once.cancel
      periodic.cancel
      val queued = schedulerCompat.queuedTimers(s)
      s.shutdown()
      queued shouldBe 0
    }

end CancelledTimerTest
