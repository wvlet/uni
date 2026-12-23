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

import wvlet.uni.log.{LogLevel, LogSupport}
import wvlet.uni.rx.{Rx, RxRunner}

import java.util.concurrent.TimeUnit
import scala.concurrent.{ExecutionContext, Future, Promise}

// Top-level, since Scala.js names the logger of a nested class after its outer class
class CaptureNoisy extends LogSupport:
  def fail(): Unit = warn("handler failed", IllegalStateException("boom"))

class CaptureOther extends LogSupport:
  def report(): Unit = error("other failed")

class OutputCaptureTest extends UniTest:

  test("capture log records of the current thread") {
    val logs = captureLogs {
      CaptureNoisy().fail()
      CaptureOther().report()
    }
    logs.records.map(_.level) shouldBe Seq(LogLevel.WARN, LogLevel.ERROR)
    logs.warnings shouldContain "handler failed"
    logs.warnings shouldContain "boom"
    logs.errors shouldBe "other failed"
    logs.messages shouldContain "other failed"
  }

  test("scope the capture to a logger") {
    val logs = captureLogs[CaptureNoisy] {
      CaptureNoisy().fail()
    }
    logs.warnings shouldContain "handler failed"
    // A record outside the scope goes to the enclosing capture, or prints as usual without one
    val outer = captureLogs {
      val none = captureLogs[CaptureOther] {
        CaptureNoisy().fail()
      }
      none.isEmpty shouldBe true
    }
    outer.warnings shouldContain "handler failed"
  }

  test("nested captures take records of their own block") {
    val outer = captureLogs {
      CaptureOther().report()
      val inner = captureLogs {
        CaptureNoisy().fail()
      }
      inner.warnings shouldContain "handler failed"
    }
    outer.errors shouldBe "other failed"
    outer.warnings shouldBe ""
  }

  test("hand records of a failed inner capture to the outer capture") {
    val outer = captureLogs {
      intercept[IllegalStateException] {
        captureLogs {
          CaptureNoisy().fail()
          throw IllegalStateException("inner failure")
        }
      }
    }
    outer.warnings shouldContain "handler failed"
  }

  test("reject an asynchronous block") {
    intercept[IllegalArgumentException] {
      captureLogs {
        wvlet.uni.rx.Rx.single(1)
      }
    }
  }

  private def later[A](body: => A): Rx[A] = Rx.delay(10, TimeUnit.MILLISECONDS).map(_ => body)

  test("capture logs until an Rx emits") {
    captureLogsAsync {
      CaptureOther().report()
      later(CaptureNoisy().fail())
    }.map { logs =>
      logs.errors shouldBe "other failed"
      logs.warnings shouldContain "handler failed"
    }
  }

  test("capture logs until a Future completes") {
    given ExecutionContext = ExecutionContext.parasitic
    val p                  = Promise[Unit]()
    later(p.success(())).run()
    captureLogsAsync[CaptureNoisy] {
      p.future.map(_ => CaptureNoisy().fail())
    }.map { logs =>
      logs.warnings shouldContain "handler failed"
    }
  }

  test("hand records of a failed asynchronous capture to the outer capture") {
    def failing(body: => Future[?] | Rx[?]): Rx[Any] = captureLogsAsync {
      captureLogsAsync(body)
        .map(_ => "unexpected success")
        .recover { case e: IllegalStateException =>
          e.getMessage shouldBe "inner failure"
        }
        .map(_ shouldNotBe "unexpected success")
    }.map { outer =>
      outer.records.size shouldBe 1
      outer.warnings shouldContain "handler failed"
    }

    def fail(): Nothing =
      CaptureNoisy().fail()
      throw IllegalStateException("inner failure")

    failing(later(fail())).flatMap(_ => failing(fail()))
  }

  test("fail when a captured Rx ends without a value") {
    captureLogsAsync(Rx.empty[Int])
      .map(_ => false)
      .recover { case _: RxCompletedWithoutValue =>
        true
      }
      .map(_ shouldBe true)
  }

  test("end the capture when it is cancelled") {
    var cancelled = false
    val outer     = captureLogs {
      val never = captureLogsAsync {
        CaptureNoisy().fail()
        Rx.future(Promise[Unit]().future)(using ExecutionContext.parasitic)
          .onCancel {
            cancelled = true
          }
      }
      RxRunner.runContinuously(never)(_ => ()).cancel
      // No longer captured by the cancelled one
      CaptureOther().report()
    }
    cancelled shouldBe true
    outer.warnings shouldContain "handler failed"
    outer.errors shouldBe "other failed"
  }

  test("each subscription captures its own logs") {
    val capture = captureLogsAsync {
      CaptureNoisy().fail()
      Rx.single(())
    }
    capture.flatMap(_ => capture).map(_.records.size shouldBe 1)
  }

  test("capture stdout and stderr") {
    val out = captureStdout {
      println("hello stdout")
    }
    out shouldBe s"hello stdout${System.lineSeparator()}"
    val err = captureStderr {
      Console.err.println("hello stderr")
    }
    err shouldBe s"hello stderr${System.lineSeparator()}"
  }

  test("pass through an exception from the block") {
    val e = intercept[IllegalStateException] {
      captureStdout {
        throw IllegalStateException("fail")
      }
    }
    e.getMessage shouldBe "fail"
  }

end OutputCaptureTest
