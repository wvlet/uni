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

import java.io.EOFException

class FileHandleTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("file-handle-test")

  private def bytes(values: Int*): Array[Byte] = values.map(_.toByte).toArray

  private def withFile[A](path: IOPath, options: OpenOptions = OpenOptions.default)(
      body: FileHandle => A
  ): A =
    val h = FileSystem.openFile(path, options)
    try body(h)
    finally h.close()

  test("append returns the position and grows the file") {
    val file = testDir / "append" / "log.bin"
    withFile(file) { h =>
      h.size shouldBe 0L
      h.append(bytes(1, 2, 3)) shouldBe 0L
      h.append(bytes(9, 4, 5, 9), 1, 2) shouldBe 3L
      h.size shouldBe 5L
    }
    FileSystem.readBytes(file).toSeq shouldBe bytes(1, 2, 3, 4, 5).toSeq
  }

  test("append after reopen continues at the end") {
    val file = testDir / "reopen.bin"
    withFile(file)(_.append(bytes(1, 2)))
    withFile(file) { h =>
      h.size shouldBe 2L
      h.append(bytes(3)) shouldBe 2L
    }
    FileSystem.readBytes(file).toSeq shouldBe bytes(1, 2, 3).toSeq
  }

  test("pread at offsets") {
    val file = testDir / "pread.bin"
    val data = Array.tabulate[Byte](1000)(i => (i * 7).toByte)
    FileSystem.writeBytes(file, data)
    withFile(file, OpenOptions.readOnly) { h =>
      h.read(0, 4).toSeq shouldBe data.take(4).toSeq
      h.read(500, 10).toSeq shouldBe data.slice(500, 510).toSeq
      // Short at the end of the file
      h.read(995, 10).toSeq shouldBe data.slice(995, 1000).toSeq
      h.read(1000, 10).length shouldBe 0

      val buf = new Array[Byte](8)
      h.read(10, buf, 2, 4) shouldBe 4
      buf.slice(2, 6).toSeq shouldBe data.slice(10, 14).toSeq
      h.read(1000, buf, 0, 4) shouldBe -1
      h.read(2000, buf, 0, 0) shouldBe -1
      h.read(10, buf, 0, 0) shouldBe 0

      h.readFully(990, buf, 0, 8)
      buf.toSeq shouldBe data.slice(990, 998).toSeq
      intercept[EOFException] {
        h.readFully(996, buf, 0, 8)
      }
    }
  }

  test("write at offsets, past the end leaving zeros") {
    val file = testDir / "pwrite.bin"
    withFile(file, OpenOptions.default.withMode(OpenMode.Truncate)) { h =>
      h.append(bytes(1, 2, 3, 4))
      h.write(1, bytes(8, 9))
      h.write(6, bytes(0, 7, 0), 1, 1)
      h.size shouldBe 7L
      h.read(0, 10).toSeq shouldBe bytes(1, 8, 9, 4, 0, 0, 7).toSeq
    }
  }

  test("truncate then reopen") {
    val file = testDir / "truncate.bin"
    withFile(file) { h =>
      h.append(bytes(1, 2, 3, 4, 5))
      h.truncate(3)
      h.size shouldBe 3L
      // A larger size leaves the file unchanged
      h.truncate(10)
      h.size shouldBe 3L
      h.append(bytes(6)) shouldBe 3L
    }
    withFile(file) { h =>
      h.size shouldBe 4L
      h.read(0, 10).toSeq shouldBe bytes(1, 2, 3, 6).toSeq
      h.truncate(0)
    }
    FileSystem.readBytes(file).length shouldBe 0
  }

  test("sync and datasync") {
    val file = testDir / "sync.bin"
    withFile(file) { h =>
      h.append(bytes(1))
      h.datasync()
      h.append(bytes(2))
      h.sync()
    }
    withFile(file, OpenOptions.readOnly) { h =>
      h.sync()
      h.datasync()
    }
    FileSystem.readBytes(file).toSeq shouldBe bytes(1, 2).toSeq
  }

  test("open modes") {
    val file = testDir / "modes.bin"
    intercept[NoSuchFileException] {
      FileSystem.openFile(file, OpenOptions.readOnly)
    }
    withFile(file, OpenOptions.default.withMode(OpenMode.CreateNew))(_.append(bytes(1, 2)))
    intercept[FileAlreadyExistsException] {
      FileSystem.openFile(file, OpenOptions.default.withMode(OpenMode.CreateNew))
    }
    withFile(file)(_.size shouldBe 2L)
    withFile(file, OpenOptions.default.withMode(OpenMode.Truncate))(_.size shouldBe 0L)
  }

  test("reject writes on a read-only handle") {
    val file = testDir / "readonly.bin"
    FileSystem.writeBytes(file, bytes(1))
    withFile(file, OpenOptions.readOnly) { h =>
      val e = intercept[IOOperationException] {
        h.append(bytes(2))
      }
      e.code shouldBe FileErrorCode.PermissionDenied
      intercept[IOOperationException](h.truncate(0))
    }
    FileSystem.readBytes(file).toSeq shouldBe bytes(1).toSeq
  }

  test("reject a directory") {
    val e = intercept[IOOperationException] {
      FileSystem.openFile(testDir, OpenOptions.readOnly)
    }
    e.code shouldBe FileErrorCode.IsDirectory
  }

  test("report a directory as an existing file to CreateNew") {
    intercept[FileAlreadyExistsException] {
      FileSystem.openFile(testDir, OpenOptions.default.withMode(OpenMode.CreateNew))
    }
  }

  test("fail after close, and close twice") {
    val h = FileSystem.openFile(testDir / "closed.bin")
    h.close()
    h.close()
    val calls: Seq[() => Any] = Seq(
      () => h.size,
      () => h.append(bytes(1)),
      () => h.write(0, bytes(1)),
      () => h.read(0, 1),
      () => h.truncate(0),
      () => h.preallocate(10),
      () => h.sync(),
      () => h.datasync()
    )
    calls.foreach { call =>
      val e = intercept[IOOperationException](call())
      e.code shouldBe FileErrorCode.Other
    }
  }

  test("preallocate grows the file with zeros and keeps existing bytes") {
    val file = testDir / "prealloc" / "segment.log"
    withFile(file) { h =>
      h.append(bytes(1, 2, 3))
      h.preallocate(3 * 1024 * 1024 + 5)
      h.size shouldBe (3L * 1024 * 1024 + 5)
      h.read(0, 4).toSeq shouldBe bytes(1, 2, 3, 0).toSeq
      h.read(3L * 1024 * 1024, 5).toSeq shouldBe bytes(0, 0, 0, 0, 0).toSeq
      // A smaller size never shrinks the file
      h.preallocate(10)
      h.size shouldBe (3L * 1024 * 1024 + 5)
      intercept[IllegalArgumentException](h.preallocate(-1))
    }
  }

  test("preallocate, write at tracked offsets, then reopen and read") {
    val file    = testDir / "prealloc-log.bin"
    val records = Seq(bytes(1, 2), bytes(3, 4, 5), bytes(6))
    withFile(file, OpenOptions.default.withMode(OpenMode.Truncate)) { h =>
      h.preallocate(4096)
      var offset = 0L
      records.foreach { r =>
        h.write(offset, r)
        h.datasync()
        offset += r.length
      }
      h.size shouldBe 4096L
    }
    withFile(file, OpenOptions.readOnly) { h =>
      h.size shouldBe 4096L
      h.read(0, 8).toSeq shouldBe bytes(1, 2, 3, 4, 5, 6, 0, 0).toSeq
    }
  }

  test("append tracks the end across appends, writes, truncate, and preallocate") {
    val file = testDir / "append-track.bin"
    withFile(file, OpenOptions.default.withMode(OpenMode.Truncate)) { h =>
      h.append(bytes(1, 2)) shouldBe 0L
      h.append(bytes(3)) shouldBe 2L
      // A write inside the file leaves the end; one past it moves the end
      h.write(0, bytes(9))
      h.append(bytes(4)) shouldBe 3L
      h.write(7, bytes(8))
      h.append(bytes(5)) shouldBe 8L
      // An empty write past the end doesn't grow the file
      h.write(100, Array.emptyByteArray)
      h.append(bytes(5)) shouldBe 9L
      h.truncate(2)
      h.append(bytes(6)) shouldBe 2L
      h.preallocate(16)
      h.append(bytes(7)) shouldBe 16L
      h.size shouldBe 17L
    }
    FileSystem.readBytes(file).take(3).toSeq shouldBe bytes(9, 2, 6).toSeq
  }

  test("reject preallocate on a read-only handle") {
    val file = testDir / "readonly-prealloc.bin"
    FileSystem.writeBytes(file, bytes(1))
    withFile(file, OpenOptions.readOnly) { h =>
      val e = intercept[IOOperationException](h.preallocate(100))
      e.code shouldBe FileErrorCode.PermissionDenied
    }
    FileSystem.readBytes(file).length shouldBe 1
  }

  test("reject bad arguments") {
    withFile(testDir / "args.bin") { h =>
      intercept[IndexOutOfBoundsException](h.append(bytes(1, 2), 1, 2))
      intercept[IllegalArgumentException](h.write(-1, bytes(1)))
      intercept[IllegalArgumentException](h.truncate(-1))
    }
  }

end FileHandleTest
