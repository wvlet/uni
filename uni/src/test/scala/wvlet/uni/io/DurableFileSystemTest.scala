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

import java.io.IOException

class DurableFileSystemTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("durable-fs-test")

  private val syncCreateNew = WriteOptions.default.withMode(WriteMode.CreateNew).withSync(true)

  test("write bytes with sync") {
    val file = testDir / "sync" / "bytes.bin"
    val data = Array[Byte](1, 2, 3, -1)
    FileSystem.writeBytes(file, data, WriteOptions.default.withSync(true))
    FileSystem.readBytes(file).toSeq shouldBe data.toSeq

    FileSystem.writeBytes(
      file,
      Array[Byte](4),
      WriteOptions.default.withMode(WriteMode.Append).withSync(true)
    )
    FileSystem.readBytes(file).toSeq shouldBe Seq[Byte](1, 2, 3, -1, 4)
  }

  test("write string with sync and CreateNew") {
    val file = testDir / "sync" / "string.txt"
    FileSystem.writeString(file, "hello", syncCreateNew)
    FileSystem.readString(file) shouldBe "hello"

    val e = intercept[FileAlreadyExistsException] {
      FileSystem.writeString(file, "again", syncCreateNew)
    }
    e shouldMatch { case _: IOException =>
    }
    FileSystem.readString(file) shouldBe "hello"
  }

  test("write without sync through WriteOptions") {
    val file = testDir / "nosync.txt"
    FileSystem.writeString(file.path, "a", WriteOptions.default)
    FileSystem.writeString(file.path, "b", WriteOptions.default.withMode(WriteMode.Append))
    FileSystem.readString(file) shouldBe "ab"
  }

  test("writeStream with sync") {
    val file = testDir / "sync" / "stream.txt"
    val out  = FileSystem.writeStream(file, WriteOptions.default.withSync(true))
    try
      out.write("line1\n".getBytes("UTF-8"))
      out.write('x'.toInt)
    finally
      out.close()
    FileSystem.readString(file) shouldBe "line1\nx"
  }

  test("moveIfAbsent publishes a free name") {
    val src = testDir / "put" / "a.tmp"
    val dst = testDir / "put" / "nested" / "a.dat"
    FileSystem.writeString(src, "payload", syncCreateNew)
    FileSystem.moveIfAbsent(src, dst) shouldBe true
    FileSystem.exists(src) shouldBe false
    FileSystem.readString(dst) shouldBe "payload"
  }

  test("moveIfAbsent returns false on a taken name") {
    val src = testDir / "put" / "b.tmp"
    val dst = testDir / "put" / "b.dat"
    FileSystem.writeString(dst, "first")
    FileSystem.writeString(src, "second")
    FileSystem.moveIfAbsent(src, dst) shouldBe false
    FileSystem.readString(dst) shouldBe "first"
    FileSystem.readString(src) shouldBe "second"
  }

  test("moveIfAbsent with a missing source throws NoSuchFileException") {
    intercept[NoSuchFileException] {
      FileSystem.moveIfAbsent(testDir / "put" / "missing.tmp", testDir / "put" / "missing.dat")
    }
    FileSystem.exists(testDir / "put" / "missing.dat") shouldBe false
  }

  test("atomicReplace overwrites the target") {
    val src = testDir / "replace" / "pointer.tmp"
    val dst = testDir / "replace" / "pointer"
    FileSystem.writeString(dst, "v1")
    FileSystem.writeString(src, "v2", syncCreateNew)
    FileSystem.atomicReplace(src, dst)
    FileSystem.exists(src) shouldBe false
    FileSystem.readString(dst) shouldBe "v2"

    // Also works when the target is new
    val fresh = testDir / "replace" / "new" / "pointer"
    FileSystem.writeString(src, "v3")
    FileSystem.atomicReplace(src.path, fresh.path)
    FileSystem.readString(fresh) shouldBe "v3"
  }

  test("atomicReplace with a missing source throws NoSuchFileException") {
    intercept[NoSuchFileException] {
      FileSystem.atomicReplace(testDir / "replace" / "missing", testDir / "replace" / "target")
    }
  }

  test("syncDirectory") {
    val dir = testDir / "syncdir"
    FileSystem.createDirectory(dir)
    FileSystem.writeString(dir / "f", "x", syncCreateNew)
    FileSystem.syncDirectory(dir)
    FileSystem.syncDirectory(dir.path)
  }

  test("missing files raise IOException") {
    intercept[IOException] {
      FileSystem.readBytes(testDir / "no-such-dir" / "no-such-file")
    }
  }

  test("other file system errors raise IOException") {
    // Reading a directory as a file fails with EISDIR (or the platform's equivalent)
    intercept[IOException] {
      FileSystem.readBytes(testDir)
    }
  }

  test("async errors raise IOException subtypes") {
    FileSystem
      .readBytesAsync(testDir / "no-such-async")
      .failed
      .map { e =>
        e shouldMatch { case _: IOException =>
        }
      }(using scala.concurrent.ExecutionContext.parasitic)
  }

end DurableFileSystemTest
