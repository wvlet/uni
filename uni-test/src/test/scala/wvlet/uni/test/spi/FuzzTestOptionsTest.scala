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
import wvlet.uni.test.Framework
import wvlet.uni.test.UniTest
import wvlet.uni.test.fuzz.FuzzOptions

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise

/**
  * The `--fuzz-*` test options, from parsing to a suite that runs with them
  */
class FuzzTestOptionsTest extends UniTest:
  private given ExecutionContext = wvlet.uni.test.compat.executionContext

  test("parse the fuzz options beside the others") {
    val c = TestConfig.parse(
      Array(
        "enc*ID",
        "--fuzz-seconds",
        "300",
        "--fuzz-iterations",
        "20",
        "--fuzz-seed",
        "-42",
        "--tags",
        "slow"
      )
    )
    c.fuzz shouldBe FuzzOptions(Some(300), Some(20), Some(-42L))
    c.namePatterns shouldBe List("enc*ID")
    c.includeTags shouldBe Set("slow")
    c.errors shouldBe Nil
    c.warning shouldBe None
    TestConfig.parse(Array("encode")).fuzz shouldBe FuzzOptions.empty
  }

  test("report missing and bad values") {
    def error(args: String*): String =
      val errors = TestConfig.parse(args.toArray).errors
      errors.size shouldBe 1
      errors.head
    error("--fuzz-seconds") shouldBe "--fuzz-seconds: missing value"
    error("--fuzz-seconds", "5m") shouldContain "--fuzz-seconds: "
    error("--fuzz-seconds", "5m") shouldContain "'5m'"
    error("--fuzz-iterations", "-1") shouldContain "'-1'"
    error("--fuzz-iterations", "3000000000") shouldContain "'3000000000'"
    error("--fuzz-seed", "abc") shouldContain "'abc'"
    error("--fuzz-seed", "--tags", "ui") shouldBe "--fuzz-seed: missing value"
  }

  test("options of the command line come before those of the build") {
    // sbt passes the arguments of testOnly first, then Tests.Argument of the build
    val c = TestConfig.parse(
      Array("--fuzz-seed", "1", "--fuzz-seconds", "2", "--fuzz-seed", "3", "--fuzz-seconds", "4")
    )
    c.fuzz shouldBe FuzzOptions(seconds = Some(2), seed = Some(1))
  }

  test("a runner does not start with a bad value") {
    val e = intercept[IllegalArgumentException] {
      Framework().runner(
        Array("--no-log-capture", "--fuzz-seconds", "5m", "--fuzz-seed"),
        Array.empty,
        null
      )
    }
    e.getMessage shouldContain "--fuzz-seconds"
    e.getMessage shouldContain "--fuzz-seed: missing value"
  }

  /** Run FuzzOptionsFixture with the test options, and return what its test reported */
  private def runFixture(args: String*): Future[String] =
    val runner = UniTestRunner(
      Array("--no-log-capture") ++ args,
      Array.empty,
      SuiteClassLoader.of(getClass)
    )
    val taskDef = TaskDef(
      classOf[FuzzOptionsFixture].getName,
      UniTestFingerprint,
      false,
      Array(SuiteSelector())
    )
    // deserializeTask creates the task as the workers of Scala.js and Scala Native do
    val task    = runner.deserializeTask("", _ => taskDef).asInstanceOf[UniTestTask]
    val report  = Promise[String]()
    val handler =
      new EventHandler:
        override def handle(event: Event): Unit = report.trySuccess(
          event.throwable().get().getMessage
        )
    task.execute(handler, Array.empty[Logger], _ => ())
    report.future

  test("suites that run at the same time keep their own options") {
    val a = runFixture("--fuzz-iterations", "3", "--fuzz-seed", "1")
    val b = runFixture("--fuzz-iterations", "5", "--fuzz-seed", "2")
    for
      reportA <- a
      reportB <- b
    yield
      reportA shouldContain "field=3, exact=10, seed=1"
      reportB shouldContain "field=5, exact=10, seed=2"
  }

end FuzzTestOptionsTest

// Package-private, so sbt does not discover it; only FuzzTestOptionsTest runs it
private[spi] class FuzzOptionsFixture extends UniTest:
  // Created before the runner can pass the options to the suite
  private val target = fuzz("options-field")

  test("report what ran") {
    var field = 0
    target(_ => field += 1)
    var exact = 0
    fuzz("options-exact").withIterations(10).noEnvOverrides(_ => exact += 1)
    val failure = intercept[Exception] {
      fuzz("options-seed")
        .withCrashDir("target/fuzz-test")
        .withSeeds("x")(_ => throw IllegalStateException("x"))
    }
    val seed = "seed=(-?[0-9]+)".r.findFirstMatchIn(failure.getMessage).get.group(1)
    fail(s"field=${field}, exact=${exact}, seed=${seed}")
  }
