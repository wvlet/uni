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

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.UniTest

class ConcurrentFolderTest extends UniTest:
  FileSystemInit.init()

  test("threads create folders in the same missing parent") {
    val root    = FileSystem.createTempDirectory("concurrent-folders")
    val threads = 8
    val errors  = ConcurrentLinkedQueue[Throwable]()
    for round <- 1 to 200 do
      val start   = CyclicBarrier(threads)
      val workers = (1 to threads).map { i =>
        val create: Runnable =
          () =>
            try
              start.await()
              FileSystem.createDirectory(root / s"r${round}" / "a" / "b" / s"t${i}")
            catch
              case e: Throwable =>
                errors.add(e)
        Thread(create)
      }
      workers.foreach(_.start())
      workers.foreach(_.join())
    errors.asScala.headOption.map(_.getMessage) shouldBe None
    FileSystem.deleteRecursively(root)
  }

  test("reads files of any size whole") {
    val root = FileSystem.createTempDirectory("read-bytes")
    for size <- Seq(0, 1, 511, 512, 513, 8191, 8192, 1000003) do
      val bytes = Array.tabulate(size)(i => (i * 31).toByte)
      FileSystem.writeBytes(root / "f", bytes)
      java.util.Arrays.equals(FileSystem.readBytes(root / "f"), bytes) shouldBe true
    FileSystem.deleteRecursively(root)
  }

end ConcurrentFolderTest
