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

import scala.concurrent.ExecutionContext

class FileSystemErrorTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("fs-error-test")

  private given ExecutionContext = ExecutionContext.parasitic

  private def newFile(name: String, content: String = "x"): IOPath =
    val file = testDir / name
    FileSystem.writeString(file, content)
    file

  private def newDir(name: String): IOPath =
    val dir = testDir / name
    FileSystem.createDirectory(dir)
    dir

  private def code(body: => Any): FileErrorCode = intercept[IOOperationException](body).code

  test("reading a missing file throws NoSuchFileException") {
    val missing = testDir / "missing.txt"
    intercept[NoSuchFileException](FileSystem.readBytes(missing))
    intercept[NoSuchFileException](FileSystem.readString(missing))
    intercept[NoSuchFileException](FileSystem.readLines(missing))
    intercept[NoSuchFileException](FileSystem.readStream(missing))
    intercept[NoSuchFileException](FileSystem.readChunks(missing))
    intercept[NoSuchFileException](FileSystem.readBytes(testDir / "no-dir" / "missing.txt"))
  }

  test("reading a missing file asynchronously fails with NoSuchFileException") {
    FileSystem
      .readStringAsync(testDir / "missing-async.txt")
      .failed
      .map { e =>
        e shouldMatch { case _: NoSuchFileException =>
        }
      }
  }

  test("reading a directory throws IsDirectory") {
    val dir = newDir("read-dir")
    code(FileSystem.readBytes(dir)) shouldBe FileErrorCode.IsDirectory
    code(FileSystem.readString(dir)) shouldBe FileErrorCode.IsDirectory
    code {
      val in = FileSystem.readStream(dir)
      try in.read()
      finally in.close()
    } shouldBe FileErrorCode.IsDirectory
  }

  test("reading under a file throws NotDirectory") {
    if IOPath.isWindows then
      skip("Windows reports a file used as a folder as a missing path")
    val file = newFile("read-parent-file")
    code(FileSystem.readBytes(file / "child")) shouldBe FileErrorCode.NotDirectory
  }

  test("CreateNew onto an existing file throws FileAlreadyExistsException") {
    val file = newFile("create-new.txt", "first")
    intercept[FileAlreadyExistsException] {
      FileSystem.writeString(file, "again", WriteMode.CreateNew)
    }
    intercept[FileAlreadyExistsException] {
      FileSystem.writeBytes(file, Array[Byte](1), WriteMode.CreateNew)
    }
    intercept[FileAlreadyExistsException] {
      val out = FileSystem.writeStream(file, WriteMode.CreateNew)
      out.write(1)
      out.close()
    }
    FileSystem.readString(file) shouldBe "first"
  }

  test("CreateNew onto an existing file fails asynchronously with FileAlreadyExistsException") {
    val file = newFile("create-new-async.txt")
    FileSystem
      .writeStringAsync(file, "again", WriteMode.CreateNew)
      .failed
      .map { e =>
        e shouldMatch { case _: FileAlreadyExistsException =>
        }
      }
  }

  test("writing to a directory throws IsDirectory") {
    val dir = newDir("write-dir")
    code(FileSystem.writeString(dir, "x")) shouldBe FileErrorCode.IsDirectory
    code(FileSystem.appendString(dir, "x")) shouldBe FileErrorCode.IsDirectory
  }

  test("writing under a file throws NotDirectory") {
    if IOPath.isWindows then
      skip("Windows reports a file used as a folder as a missing path")
    val file = newFile("write-parent-file")
    code(FileSystem.writeString(file / "child", "x")) shouldBe FileErrorCode.NotDirectory
  }

  test("createDirectory over a file throws FileAlreadyExistsException") {
    val file = newFile("mkdir-over-file")
    intercept[FileAlreadyExistsException](FileSystem.createDirectory(file))
    FileSystem.isFile(file) shouldBe true
  }

  test("createDirectory of an existing directory succeeds") {
    val dir = newDir("mkdir-twice")
    FileSystem.createDirectory(dir)
    FileSystem.isDirectory(dir) shouldBe true
  }

  test("delete of a non-empty directory throws NotEmpty") {
    val dir = newDir("delete-non-empty")
    FileSystem.writeString(dir / "f.txt", "x")
    code(FileSystem.delete(dir)) shouldBe FileErrorCode.NotEmpty
    FileSystem.exists(dir / "f.txt") shouldBe true
  }

  test("delete of a missing path returns false") {
    FileSystem.delete(testDir / "delete-missing") shouldBe false
    FileSystem.deleteRecursively(testDir / "delete-missing") shouldBe false
    FileSystem.deleteIfExists(testDir / "delete-missing") shouldBe false
  }

  test("delete removes files and empty directories") {
    val file = newFile("delete-file")
    FileSystem.delete(file) shouldBe true
    val dir = newDir("delete-empty")
    FileSystem.delete(dir) shouldBe true
    FileSystem.exists(dir) shouldBe false
  }

  test("copy and move with a missing source throw NoSuchFileException") {
    intercept[NoSuchFileException] {
      FileSystem.copy(testDir / "copy-missing", testDir / "copy-target")
    }
    intercept[NoSuchFileException] {
      FileSystem.move(testDir / "move-missing", testDir / "move-target")
    }
    FileSystem.exists(testDir / "copy-target") shouldBe false
    FileSystem.exists(testDir / "move-target") shouldBe false
  }

  test("copy and move onto an existing file throw FileAlreadyExistsException") {
    val source = newFile("copy-src", "source")
    val target = newFile("copy-dst", "target")
    intercept[FileAlreadyExistsException](FileSystem.copy(source, target))
    intercept[FileAlreadyExistsException](FileSystem.move(source, target))
    FileSystem.readString(target) shouldBe "target"
    FileSystem.readString(source) shouldBe "source"
  }

  test("list and info of a missing path return empty results") {
    FileSystem.list(testDir / "list-missing") shouldBe Seq.empty
    FileSystem.info(testDir / "info-missing").exists shouldBe false
  }

  test("reading a file without read permission throws PermissionDenied") {
    if IOPath.isWindows then
      skip("POSIX permissions are not available on Windows")
    val file = newFile("no-read.txt")
    FileSystem.setPermissions(file, PermSet.empty)
    try
      val readable =
        try
          FileSystem.readBytes(file)
          true
        catch
          case _: IOOperationException =>
            false
      if readable then
        skip("Running with privileges that ignore file permissions")
      code(FileSystem.readBytes(file)) shouldBe FileErrorCode.PermissionDenied
      code(FileSystem.writeString(file, "y")) shouldBe FileErrorCode.PermissionDenied
      code(FileSystem.copy(file, testDir / "no-read-copy.txt")) shouldBe
        FileErrorCode.PermissionDenied
    finally
      FileSystem.setPermissions(file, PermSet("rw-------"))
  }

  test("a file in a folder that can't be searched throws PermissionDenied, not NoSuchFile") {
    if IOPath.isWindows then
      skip("POSIX permissions are not available on Windows")
    val dir  = newDir("locked")
    val file = dir / "f.txt"
    FileSystem.writeString(file, "x")
    FileSystem.setPermissions(dir, PermSet.empty)
    try
      if FileSystem.exists(file) then
        skip("Running with privileges that ignore file permissions")
      code(FileSystem.readBytes(file)) shouldBe FileErrorCode.PermissionDenied
    finally
      FileSystem.setPermissions(dir, PermSet("rwx------"))
  }

  test("the error code survives as a plain IOException") {
    val e = intercept[java.io.IOException](FileSystem.readBytes(newDir("as-io-exception")))
    e shouldMatch {
      case op: IOOperationException if op.code == FileErrorCode.IsDirectory =>
    }
  }

end FileSystemErrorTest
