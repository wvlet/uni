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

import sbt.testing.Runner
import sbt.testing.Task
import sbt.testing.TaskDef
import wvlet.uni.test.FuzzCheck
import wvlet.uni.test.fuzz.FuzzOptions

import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NoStackTrace

/**
  * sbt test runner for UniTest
  */
class UniTestRunner(_args: Array[String], _remoteArgs: Array[String], testClassLoader: ClassLoader)
    extends Runner:

  def args: Array[String]         = _args
  def remoteArgs(): Array[String] = _remoteArgs

  // Parse test configuration from arguments
  private val config: TestConfig = TestConfig.parse(_args)

  if config.errors.nonEmpty then
    throw InvalidTestOptions(config.errors)

  // Shared test statistics across all test tasks
  private val stats: TestStats = TestStats()

  // Apply log configuration at runner initialization
  TestConfig.apply(config)

  // Keep log records next to the test results they belong to in sbt's per-suite output
  private val uninstallLogCapture: () => Unit =
    if config.logCaptureEnabled then
      TestLogCapture.install()
    else
      () => ()

  private val warned = AtomicBoolean(false)

  override def tasks(taskDefs: Array[TaskDef]): Array[Task] =
    // Warn only from the runner that receives suites. Worker runners, and runners of projects
    // without UniTest suites, would repeat the same message.
    if taskDefs.nonEmpty && warned.compareAndSet(false, true) then
      config.warning.foreach(Console.err.println)
      FuzzOptions
        .fromEnv(FuzzCheck.env)
        ._2
        .foreach(e => Console.err.println(s"[uni-test] Ignored environment variable ${e}"))
    taskDefs.map { td =>
      UniTestTask(td, testClassLoader, config, stats)
    }

  override def done(): String =
    uninstallLogCapture()
    val summary = stats.summary
    if summary.isEmpty then
      ""
    else
      val timeStr = TestStats.formatTime(stats.totalTime)
      s"Total: ${summary} (${timeStr})"

  // The following methods are defined for Scala.js support:

  /**
    * Receive a message from the test server. Not used in our implementation.
    */
  def receiveMessage(msg: String): Option[String] = None

  /**
    * Deserialize a task from a string representation. Used for remote test execution.
    */
  def deserializeTask(task: String, deserializer: String => TaskDef): Task = UniTestTask(
    deserializer(task),
    testClassLoader,
    config,
    stats
  )

  /**
    * Serialize a task to a string representation. Used for remote test execution.
    */
  def serializeTask(task: Task, serializer: TaskDef => String): String = serializer(task.taskDef())

end UniTestRunner

/**
  * Stops a run whose test options have missing or bad values. It has no stack trace, which would
  * bury the message in sbt's output.
  */
class InvalidTestOptions(errors: List[String])
    extends IllegalArgumentException(s"[uni-test] Invalid test options: ${errors.mkString(", ")}")
    with NoStackTrace
