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
package wvlet.uni.io

import wvlet.uni.test.UniTest

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class DurableFileSystemRaceTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("durable-race-test")

  test("exactly one of concurrent moveIfAbsent callers wins") {
    val writers = 8
    for round <- 1 to 20 do
      val target  = testDir / s"entry-${round}.log"
      val start   = CountDownLatch(1)
      val wins    = AtomicInteger(0)
      val errors  = ConcurrentLinkedQueue[Throwable]()
      val threads = (0 until writers).map { i =>
        val tmp = testDir / s"entry-${round}-${i}.tmp"
        FileSystem.writeString(tmp, s"writer-${i}", WriteOptions.default.withSync(true))
        Thread { () =>
          try
            start.await()
            if FileSystem.moveIfAbsent(tmp, target) then
              wins.incrementAndGet()
            else
              FileSystem.delete(tmp)
            ()
          catch
            case e: Throwable =>
              errors.add(e)
              ()
        }
      }
      threads.foreach(_.start())
      start.countDown()
      threads.foreach(_.join())
      errors.isEmpty shouldBe true
      wins.get() shouldBe 1
      FileSystem.readString(target).startsWith("writer-") shouldBe true
    end for
    // Every losing temp file was cleaned up, every winner was moved
    FileSystem.list(testDir).filter(_.fileName.endsWith(".tmp")) shouldBe Seq.empty
  }

  test("recursive list tolerates concurrent deletes") {
    val root = testDir / "walk"
    for
      d <- 0 until 20;
      f <- 0 until 20
    do
      FileSystem.writeString(root / s"d${d}" / s"f${f}.txt", "x")
    val deleter = Thread { () =>
      for d <- 0 until 20 do
        FileSystem.deleteRecursively(root / s"d${d}")
      ()
    }
    deleter.start()
    // Must not throw while entries vanish under the walk
    for _ <- 0 until 20 do
      FileSystem.list(root, ListOptions.default.withRecursive(true))
    deleter.join()
    FileSystem.list(root, ListOptions.default.withRecursive(true)) shouldBe Seq.empty
  }

end DurableFileSystemRaceTest
