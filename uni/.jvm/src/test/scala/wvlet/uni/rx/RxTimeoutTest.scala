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
import scala.collection.mutable.ArrayBuffer
import scala.util.Try

class RxTimeoutTest extends UniTest:

  test("timeout should complete normally if within limit") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(Rx.delay(10, TimeUnit.MILLISECONDS).map(_ => "done").timeout(100))(events += _)
    time.advance(10)
    events.toSeq shouldBe Seq(OnNext("done"), OnCompletion)
    time.pendingTasks shouldBe 0
  }

  test("timeout should emit TimeoutException if exceeded") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val events                     = ArrayBuffer.empty[RxEvent]
    RxRunner.run(Rx.delay(200, TimeUnit.MILLISECONDS).map(_ => "done").timeout(50))(events += _)
    time.advance(49)
    events.toSeq shouldBe Nil
    time.advance(1)
    events.toSeq shouldMatch {
      case Seq(OnFailure(Rx.TimeoutException(50, TimeUnit.MILLISECONDS))) =>
    }
    time.pendingTasks shouldBe 0
  }

  test("timeout should trigger before slow single operation completes") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val rx                         = Rx.single {
      time.advance(50)
      "done"
    }

    val result = Try {
      rx.timeout(50).await
    }

    result.isFailure shouldBe true
  }

  test("timeout with custom time unit, on the system clock") {
    val never  = RxDeferred[String]().get
    val result = Try {
      never.timeout(1, TimeUnit.SECONDS).await
    }

    result.isFailure shouldBe true
    result.failed.get shouldMatch { case Rx.TimeoutException(1, TimeUnit.SECONDS) =>
    }
  }

  test("timeout on sequence should work for first element") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    Rx.single(42).timeout(100).await shouldBe 42
    time.pendingTasks shouldBe 0
  }

  test("TimeoutException message format") {
    val ex = Rx.TimeoutException(100, TimeUnit.MILLISECONDS)

    ex.getMessage shouldBe "Operation timed out after 100 milliseconds"
  }

  test("timeout should not terminate multi-element stream prematurely") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    Rx.fromSeq(Seq(1, 2, 3, 4, 5)).timeout(100).toSeq shouldBe Seq(1, 2, 3, 4, 5)
    time.pendingTasks shouldBe 0
  }

end RxTimeoutTest
