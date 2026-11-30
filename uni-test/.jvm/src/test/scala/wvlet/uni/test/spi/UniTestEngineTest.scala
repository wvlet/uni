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

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import wvlet.uni.test.UniTest

import scala.collection.mutable.ListBuffer

/**
  * Runs selected tests through the JUnit engine, as an IDE does when a user reruns one test
  */
class UniTestEngineTest extends UniTest:

  private def runSelected(cls: Class[?], testName: String): Seq[String] =
    val id = UniqueId
      .forEngine(UniTestEngine().getId)
      .append("class", cls.getName)
      .append("test", testName)
    UniTestEngineTest.bodies.clear()
    val finished = ListBuffer.empty[String]
    LauncherFactory
      .create()
      .execute(
        LauncherDiscoveryRequestBuilder
          .request()
          .selectors(DiscoverySelectors.selectUniqueId(id))
          .build(),
        new TestExecutionListener:
          override def executionFinished(id: TestIdentifier, r: TestExecutionResult): Unit =
            if id.isTest then
              finished += id.getDisplayName
          override def executionSkipped(id: TestIdentifier, reason: String): Unit =
            finished += s"${id.getDisplayName}: skipped"
      )
    finished.toSeq

  test("selecting a test with nested tests runs only its own tests") {
    runSelected(classOf[UniTestEngineTest.Nested], "outer") shouldBe
      Seq("outer / inner / leaf", "outer / inner / other")
  }

  test("selecting a test without nested tests runs only that test") {
    runSelected(classOf[UniTestEngineTest.Nested], "another") shouldBe Seq("another")
  }

  test("selecting a nested test runs only that test") {
    val cls = classOf[UniTestEngineTest.Nested]
    runSelected(cls, "outer / inner / leaf") shouldBe Seq("outer / inner / leaf")
    UniTestEngineTest.bodies.toSeq shouldBe Seq("outer", "inner", "leaf")
  }

  test("selecting a nested container runs all tests inside it") {
    runSelected(classOf[UniTestEngineTest.Nested], "outer / inner") shouldBe
      Seq("outer / inner / leaf", "outer / inner / other")
  }

  test("selecting a top-level test whose name contains / leaves its prefix out") {
    runSelected(classOf[UniTestEngineTest.Nested], "another / one") shouldBe Seq("another / one")
  }

  test("a nested test that no longer exists is reported as skipped") {
    runSelected(classOf[UniTestEngineTest.Nested], "outer / gone") shouldBe
      Seq("outer / gone: skipped")
  }

end UniTestEngineTest

object UniTestEngineTest:
  private val bodies = ListBuffer.empty[String]

  // Nested in an object, so sbt does not discover it
  class Nested extends UniTest:
    test("outer") {
      bodies += "outer"
      test("inner") {
        bodies += "inner"
        test("leaf") {
          bodies += "leaf"
          1 shouldBe 1
        }
        test("other") {
          2 shouldBe 2
        }
      }
    }

    test("another") {
      3 shouldBe 3
    }

    test("another / one") {
      4 shouldBe 4
    }
