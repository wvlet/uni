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

import org.junit.platform.engine.DiscoverySelector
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

  private def classId(cls: Class[?]): UniqueId = UniqueId
    .forEngine(UniTestEngine().getId)
    .append("class", cls.getName)

  private def runSelected(cls: Class[?], testNames: String*): Seq[String] = runSelectors(
    testNames.map(name => DiscoverySelectors.selectUniqueId(classId(cls).append("test", name)))*
  )

  private def runSelectors(selectors: DiscoverySelector*): Seq[String] =
    UniTestEngineTest.bodies.clear()
    val finished = ListBuffer.empty[String]
    LauncherFactory
      .create()
      .execute(
        LauncherDiscoveryRequestBuilder.request().selectors(selectors*).build(),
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

  test("a test whose top-level parent no longer exists is reported as skipped") {
    val cls = classOf[UniTestEngineTest.Nested]
    runSelected(cls, "gone") shouldBe Seq("gone: skipped")
    runSelected(cls, "gone / inner") shouldBe Seq("gone / inner: skipped")
    UniTestEngineTest.bodies.toSeq shouldBe Seq.empty
    runSelected(cls, "gone", "another") shouldBe Seq("another", "gone: skipped")
  }

  test("several tests of one class are selected together") {
    val cls = classOf[UniTestEngineTest.Nested]
    runSelected(cls, "another / one", "another") shouldBe Seq("another", "another / one")
    runSelected(cls, "outer / inner / leaf", "another") shouldBe
      Seq("another", "outer / inner / leaf")
    runSelected(cls, "outer / inner / leaf", "outer / inner / other") shouldBe
      Seq("outer / inner / leaf", "outer / inner / other")
    // Selecting a parent and its child runs the child once
    runSelected(cls, "outer", "outer / inner / leaf") shouldBe
      Seq("outer / inner / leaf", "outer / inner / other")
  }

  test("selecting a whole class includes every test, whatever else is selected in it") {
    val cls     = classOf[UniTestEngineTest.Nested]
    val testId  = DiscoverySelectors.selectUniqueId(classId(cls).append("test", "another"))
    val all     = Seq("another", "another / one", "outer / inner / leaf", "outer / inner / other")
    val byClass = DiscoverySelectors.selectClass(cls)
    val byId    = DiscoverySelectors.selectUniqueId(classId(cls))
    runSelectors(testId, byId) shouldBe all
    runSelectors(byId, testId) shouldBe all
    runSelectors(testId, byClass) shouldBe all
  }

  test("tests of several classes are selected together") {
    def id(cls: Class[?], name: String) = DiscoverySelectors.selectUniqueId(
      classId(cls).append("test", name)
    )
    runSelectors(
      id(classOf[UniTestEngineTest.Nested], "another"),
      id(classOf[UniTestEngineTest.Flat], "flat 2"),
      id(classOf[UniTestEngineTest.Nested], "another / one")
    ) shouldBe Seq("another", "another / one", "flat 2")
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

  class Flat extends UniTest:
    test("flat 1") {
      1 shouldBe 1
    }

    test("flat 2") {
      2 shouldBe 2
    }

end UniTestEngineTest
