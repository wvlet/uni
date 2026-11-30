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

import org.junit.platform.engine.*
import org.junit.platform.engine.discovery.*
import org.junit.platform.engine.support.descriptor.*
import wvlet.uni.test.compat
import wvlet.uni.test.TestDef
import wvlet.uni.test.TestResult
import wvlet.uni.test.UniTest

import java.util.Optional
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
  * JUnit Platform TestEngine for UniTest.
  *
  * This enables native IDE integration (IntelliJ, VS Code) for running UniTest tests.
  */
class UniTestEngine extends TestEngine:

  override def getId: String = "uni-test"

  override def discover(request: EngineDiscoveryRequest, uniqueId: UniqueId): TestDescriptor =
    val rootDescriptor = EngineDescriptor(uniqueId, "UniTest")

    // Selected test names of each class, where None selects the whole class. Several selectors can
    // select tests of the same class, as when an IDE reruns failed tests.
    val selections = scala
      .collection
      .mutable
      .LinkedHashMap
      .empty[Class[? <: UniTest], Option[List[String]]]

    def select(clazz: Class[?], testName: Option[String]): Unit =
      if classOf[UniTest].isAssignableFrom(clazz) && !clazz.isInterface then
        val testClass = clazz.asInstanceOf[Class[? <: UniTest]]
        val names     =
          for
            selected <- selections.getOrElse(testClass, Some(Nil))
            name     <- testName
          yield selected :+ name
        selections(testClass) = names

    // Handle class selectors (run all tests in a class)
    request
      .getSelectorsByType(classOf[ClassSelector])
      .asScala
      .foreach { selector =>
        select(selector.getJavaClass, testName = None)
      }

    // Handle unique ID selectors (re-run specific tests by ID)
    // Use context class loader for IDE environments where test classes
    // are loaded by a different class loader than the engine
    val classLoader = Thread.currentThread().getContextClassLoader
    request
      .getSelectorsByType(classOf[UniqueIdSelector])
      .asScala
      .foreach { selector =>
        val selectedId = selector.getUniqueId
        // Extract class name from unique ID segments
        selectedId
          .getSegments
          .asScala
          .find(_.getType == "class")
          .foreach { segment =>
            try
              val clazz = classLoader.loadClass(segment.getValue)
              // Extract the test name if present
              val testName = selectedId
                .getSegments
                .asScala
                .find(_.getType == "test")
                .map(_.getValue)
              select(clazz, testName)
            catch
              case _: ClassNotFoundException =>
              // Ignore if class not found
          }
      }

    selections.foreach { (testClass, testNames) =>
      addTestClass(rootDescriptor, testClass, testNames)
    }

    // Handle package selectors
    request
      .getSelectorsByType(classOf[PackageSelector])
      .asScala
      .foreach { selector =>
        // Note: Package scanning would require classpath scanning
        // For now, IDE typically uses class selectors
      }

    rootDescriptor

  end discover

  override def execute(request: ExecutionRequest): Unit =
    val root     = request.getRootTestDescriptor
    val listener = request.getEngineExecutionListener

    listener.executionStarted(root)

    root
      .getChildren
      .asScala
      .foreach { classDescriptor =>
        executeClassDescriptor(classDescriptor, listener)
      }

    listener.executionFinished(root, TestExecutionResult.successful())

  /**
    * Whether the test is nested in the given parent
    */
  private def isInside(name: String, parent: String): Boolean = name.startsWith(s"${parent} / ")

  private def addTestClass(
      parent: TestDescriptor,
      testClass: Class[? <: UniTest],
      testNames: Option[List[String]]
  ): Unit =
    val classId         = parent.getUniqueId.append("class", testClass.getName)
    val classDescriptor = UniTestClassDescriptor(classId, testClass)

    // Instantiate to get registered tests (handles both classes and objects)
    try
      val instance = compat.getInstanceOf(testClass)
      val topLevel = instance.registeredTests.map(_.fullName)
      // A nested test is registered only when its parent runs, so selected ones are taken by name
      // when a top-level test can be its parent
      val selected =
        testNames match
          case None =>
            topLevel
          case Some(names) =>
            names
              .distinct
              .filter(name => topLevel.contains(name) || topLevel.exists(isInside(name, _)))
      selected.foreach { name =>
        val testId = classId.append("test", name)
        classDescriptor.addChild(UniTestMethodDescriptor(testId, name, testClass))
      }
      parent.addChild(classDescriptor)
    catch
      case e: Throwable =>
        // Failed to instantiate, add class without methods
        parent.addChild(classDescriptor)

  end addTestClass

  private def executeClassDescriptor(
      descriptor: TestDescriptor,
      listener: EngineExecutionListener
  ): Unit =
    descriptor match
      case classDesc: UniTestClassDescriptor =>
        listener.executionStarted(classDesc)

        try
          val instance = compat.getInstanceOf(classDesc.testClass)

          // Get the set of test names that were discovered (selected for execution)
          val discoveredTests =
            classDesc
              .getChildren
              .asScala
              .collect { case m: UniTestMethodDescriptor =>
                m.testName
              }
              .toSet

          // Selected tests that are registered only after their parents run
          val selectedNested = discoveredTests -- instance.registeredTests.map(_.fullName)

          // A test runs when it is selected or is a parent of a selected one
          def isSelected(name: String): Boolean =
            discoveredTests.isEmpty || discoveredTests.contains(name) ||
              selectedNested.exists(isInside(_, name))

          // A nested test also runs when one of its parents is selected
          def isSelectedNested(name: String): Boolean =
            isSelected(name) || discoveredTests.exists(isInside(name, _))

          // Use queue-based approach to handle dynamically registered nested tests
          // Filter to only discovered tests (enables single test selection in IDE)
          val testQueue = scala
            .collection
            .mutable
            .Queue
            .from(instance.registeredTests.filter(t => isSelected(t.fullName)))
          val executedTests = scala.collection.mutable.Set.empty[String]

          def runQueue(): Unit =
            while testQueue.nonEmpty do
              val testDef = testQueue.dequeue()
              if !executedTests.contains(testDef.fullName) then
                executedTests.add(testDef.fullName)

                val beforeCount = instance.registeredTests.size
                val result      = runTest(instance, testDef)
                val isContainer = instance.registeredTests.size > beforeCount

                // Report failing containers or any leaf test
                if result.isFailure || !isContainer then
                  // Find or create descriptor for this test
                  val testDescriptor = classDesc
                    .getChildren
                    .asScala
                    .collectFirst {
                      case m: UniTestMethodDescriptor if m.testName == testDef.fullName =>
                        m
                    }
                    .getOrElse {
                      val testId  = classDesc.getUniqueId.append("test", testDef.fullName)
                      val newDesc = UniTestMethodDescriptor(
                        testId,
                        testDef.fullName,
                        classDesc.testClass
                      )
                      classDesc.addChild(newDesc)
                      listener.dynamicTestRegistered(newDesc)
                      newDesc
                    }

                  listener.executionStarted(testDescriptor)
                  reportResult(testDescriptor, result, listener)

                // Queue nested tests for execution (if container didn't fail)
                if !result.isFailure && isContainer then
                  instance
                    .registeredTests
                    // Only the tests this container registered, not the unselected ones
                    .drop(beforeCount)
                    .filter(t => isSelectedNested(t.fullName))
                    .foreach(testQueue.enqueue(_))
              end if
            end while

            // Report the selected nested tests that their parents did not register, or failed before running
            classDesc
              .getChildren
              .asScala
              .collect {
                case m: UniTestMethodDescriptor
                    if selectedNested.contains(m.testName) && !executedTests.contains(m.testName) =>
                  m
              }
              .foreach(m => listener.executionSkipped(m, "Its parent failed or does not define it"))
          end runQueue

          // Same lifecycle as the sbt runner: `afterAll` runs even when `beforeAll` fails, and a
          // suite with no selected test acquires no resources
          if testQueue.nonEmpty then
            val suiteError =
              try
                instance.runBeforeAll()
                runQueue()
                None
              catch
                case e: Throwable =>
                  Some(e)
            try
              instance.runAfterAll()
            catch
              case e: Throwable =>
                suiteError match
                  case Some(first) =>
                    first.addSuppressed(e)
                  case None =>
                    throw e
            suiteError.foreach(e => throw e)

          listener.executionFinished(classDesc, TestExecutionResult.successful())
        catch
          case e: Throwable =>
            listener.executionFinished(classDesc, TestExecutionResult.failed(e))
        end try

      case _ =>
        descriptor
          .getChildren
          .asScala
          .foreach { child =>
            executeClassDescriptor(child, listener)
          }

  /**
    * Runs one test between the `before` and `after` hooks, reporting a hook failure the way the sbt
    * runner (UniTestTask) does.
    */
  private def runTest(instance: UniTest, testDef: TestDef): TestResult =
    val beforeError: Option[Throwable] =
      try
        instance.runBefore()
        None
      catch
        case e: Throwable =>
          Some(e)
    beforeError match
      case Some(e) =>
        instance.runAfterFailedBefore(e)
        TestResult.Error(testDef.fullName, s"before hook failed: ${e.getMessage}", e)
      case None =>
        val result =
          try
            Await.result(instance.executeTest(testDef)(using compat.executionContext), 30.seconds)
          catch
            case e: Throwable =>
              TestResult.Error(testDef.fullName, e.getMessage, e)
        try
          instance.runAfter()
          result
        catch
          case e: Throwable =>
            result match
              case TestResult.Failure(_, _, Some(cause)) =>
                // Keep the body's failure and attach the teardown error to it
                cause.addSuppressed(e)
                result
              case TestResult.Error(_, _, cause) =>
                cause.addSuppressed(e)
                result
              case TestResult.Failure(name, message, None) =>
                val cause = AssertionError(message)
                cause.addSuppressed(e)
                TestResult.Failure(name, message, Some(cause))
              case _ =>
                TestResult.Error(testDef.fullName, s"after hook failed: ${e.getMessage}", e)
    end match

  end runTest

  private def reportResult(
      descriptor: TestDescriptor,
      result: TestResult,
      listener: EngineExecutionListener
  ): Unit =
    result match
      case TestResult.Success(_) =>
        listener.executionFinished(descriptor, TestExecutionResult.successful())
      case TestResult.Failure(_, msg, causeOpt) =>
        val throwable = causeOpt.getOrElse(AssertionError(msg))
        listener.executionFinished(descriptor, TestExecutionResult.failed(throwable))
      case TestResult.Error(_, _, cause) =>
        listener.executionFinished(descriptor, TestExecutionResult.failed(cause))
      case TestResult.Skipped(_, reason) =>
        listener.executionSkipped(descriptor, reason)
      case TestResult.Pending(_, reason) =>
        listener.executionSkipped(descriptor, s"Pending: ${reason}")
      case TestResult.Cancelled(_, reason) =>
        listener.executionSkipped(descriptor, s"Cancelled: ${reason}")
      case TestResult.Ignored(_, reason) =>
        listener.executionSkipped(descriptor, s"Ignored: ${reason}")

end UniTestEngine

/**
  * Test descriptor for a UniTest class
  */
class UniTestClassDescriptor(uniqueId: UniqueId, val testClass: Class[? <: UniTest])
    extends AbstractTestDescriptor(uniqueId, testClass.getSimpleName, ClassSource.from(testClass)):

  override def getType: TestDescriptor.Type = TestDescriptor.Type.CONTAINER

/**
  * Test descriptor for a single test method
  */
class UniTestMethodDescriptor(uniqueId: UniqueId, val testName: String, testClass: Class[?])
    extends AbstractTestDescriptor(uniqueId, testName, ClassSource.from(testClass)):

  override def getType: TestDescriptor.Type = TestDescriptor.Type.TEST
