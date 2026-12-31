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
package wvlet.uni.test.spi

import sbt.testing.*
import wvlet.uni.test.{UniTest, compat}

import scala.collection.mutable.ArrayBuffer
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js

/** Log capture through the asynchronous `execute` that Scala.js uses */
class LogCaptureTest extends UniTest:
  private given ExecutionContext = compat.executionContext

  private def run(option: String): Future[Seq[String]] =
    val lines  = ArrayBuffer.empty[String]
    val logger =
      new Logger:
        override def ansiCodesSupported(): Boolean = false
        override def error(msg: String): Unit      = lines += msg
        override def warn(msg: String): Unit       = lines += msg
        override def info(msg: String): Unit       = lines += msg
        override def debug(msg: String): Unit      = lines += msg
        override def trace(t: Throwable): Unit     = ()
    val runner  = UniTestRunner(Array(option), Array.empty, SuiteClassLoader.of(getClass))
    val taskDef = TaskDef(
      classOf[LoggingFixture].getName,
      UniTestFingerprint,
      false,
      Array(SuiteSelector())
    )
    val done = Promise[Unit]()
    runner
      .deserializeTask("", _ => taskDef)
      .asInstanceOf[UniTestTask]
      .execute((_: Event) => (), Array[Logger](logger), _ => done.success(()))
    done
      .future
      .map { _ =>
        // The suite's loggers are not used after it ends
        warn("logged after the fixture")
        runner.done()
        lines.toSeq
      }

  end run

  test("each log appears above the result of its test, also after an asynchronous step") {
    run("--log-capture").map { lines =>
      def at(text: String): Int = lines.indexWhere(_.contains(text))
      (at("log of the first test") >= 0) shouldBe true
      (at("log of the first test") < at("+ first")) shouldBe true
      (at("+ first") < at("log after a timer")) shouldBe true
      (at("log after a timer") < at("+ second")) shouldBe true
      at("logged after the fixture") shouldBe -1
    }
  }

  test("logs stay on the console with --no-log-capture") {
    run("--no-log-capture").map { lines =>
      lines.exists(_.contains("+ first")) shouldBe true
      lines.exists(_.contains("log of the first test")) shouldBe false
    }
  }

  test("CI turns log capture on") {
    TestConfig().logCaptureEnabled shouldBe compat.env("CI").exists(v => v != "" && v != "false")
  }

  test("a page run by uni-jsenv-playwright reads the variables it passes") {
    val global = js.Dynamic.global.globalThis
    val saved  = (global.process, global.__uniPlaywright)
    try
      js.special.delete(global, "process")
      compat.env("CI") shouldBe None
      global.__uniPlaywright = js.Dynamic.literal(version = 1)
      compat.env("CI") shouldBe None
      global.__uniPlaywright = js.Dynamic.literal(env = js.Dynamic.literal(CI = "true"))
      compat.env("CI") shouldBe Some("true")
      compat.env("PATH") shouldBe None
      TestConfig().logCaptureEnabled shouldBe true
      // As a polyfill in the page does
      global.process = js.Dynamic.literal(env = js.Dynamic.literal())
      compat.env("CI") shouldBe Some("true")
    finally
      global.process = saved._1
      if js.isUndefined(saved._2) then
        js.special.delete(global, "__uniPlaywright")
      else
        global.__uniPlaywright = saved._2
  }

end LogCaptureTest

// Package-private, so sbt does not discover it; only LogCaptureTest runs it
private[spi] class LoggingFixture extends UniTest:
  test("first") {
    warn("log of the first test")
  }

  test("second") {
    val p = Promise[Unit]()
    js.timers.setTimeout(5)(p.success(()))
    p.future
      .map { _ =>
        warn("log after a timer")
      }(using compat.executionContext)
  }
