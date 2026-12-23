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
package wvlet.uni.test

import wvlet.uni.rx.RxRunner

import java.util.concurrent.Executors
import scala.concurrent.Promise

class OutputCaptureThreadTest extends UniTest:

  test("capture records from threads that run no suite") {
    val logs = captureLogs {
      val t = Thread(() => CaptureNoisy().fail())
      t.start()
      t.join()
    }
    logs.warnings shouldContain "handler failed"
  }

  test("leave records of threads running another suite alone") {
    var other = CapturedLogs(Nil)
    val logs  = captureLogs {
      // Another suite, capturing on its own thread
      val t = Thread(() =>
        spi
          .TestLogCapture
          .withSuiteThread {
            other = captureLogs {
              CaptureNoisy().fail()
            }
          }
      )
      t.start()
      t.join()
    }
    logs.isEmpty shouldBe true
    other.warnings shouldContain "handler failed"
  }

  private def onThread(body: => Unit): Unit =
    val t = Thread(() => body)
    t.start()
    t.join()

  test("keep the records of a failed asynchronous capture away from another suite") {
    val p     = Promise[Unit]()
    var other = CapturedLogs(Nil)
    val outer = captureLogs {
      val failing = captureLogsAsync {
        CaptureNoisy().fail()
        p.future
      }
      RxRunner.run(failing)(_ => ())
      onThread {
        // Another suite has a capture open while a pool thread ends the one above
        other = spi
          .TestLogCapture
          .withSuiteThread {
            captureLogs {
              onThread(p.failure(IllegalStateException("failed")))
            }
          }
      }
    }
    other.isEmpty shouldBe true
    outer.records.size shouldBe 1
  }

  test("a pool thread that opened an asynchronous capture still serves other captures") {
    val pool = Executors.newSingleThreadExecutor()
    val p    = Promise[Unit]()
    try
      val logs = captureLogs {
        pool.submit((() => RxRunner.run(captureLogsAsync(p.future))(_ => ())): Runnable).get()
        pool.submit((() => CaptureNoisy().fail()): Runnable).get()
      }
      logs.warnings shouldContain "handler failed"
    finally
      p.success(())
      pool.shutdown()
  }

end OutputCaptureThreadTest
