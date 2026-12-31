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

class FileSystemListInfoTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("list-info-test")

  private def newDir(name: String): IOPath =
    val dir = testDir / name
    FileSystem.createDirectory(dir)
    dir

  test("list children with their type, size, and modified time") {
    val dir = newDir("basic")
    FileSystem.writeString(dir / "b.txt", "hello")
    FileSystem.writeString(dir / "a.txt", "")
    FileSystem.createDirectory(dir / "c")
    FileSystem.writeString(dir / "c" / "nested.txt", "not listed")

    val entries = FileSystem.listInfo(dir)
    entries.map(_.fileName) shouldBe Seq("a.txt", "b.txt", "c")
    entries.map(_.fileType) shouldBe Seq(FileType.File, FileType.File, FileType.Directory)
    entries.map(_.path) shouldBe Seq(dir / "a.txt", dir / "b.txt", dir / "c")
    entries(0).size shouldBe 0L
    entries(1).size shouldBe 5L
    entries.foreach { e =>
      e.lastModified.map(_.toEpochMilli) shouldBe
        FileSystem.info(e.path).lastModified.map(_.toEpochMilli)
    }
  }

  test("list the same names as list with hidden files") {
    val dir = newDir("same-names")
    Seq("x.scala", ".hidden", "y", "Z.md").foreach(n => FileSystem.writeString(dir / n, n))
    FileSystem.createDirectory(dir / ".git")

    val entries = FileSystem.listInfo(dir)
    entries.map(_.path).toSet shouldBe FileSystem.list(dir, ListOptions(includeHidden = true)).toSet
    entries.filter(_.isHidden).map(_.fileName) shouldBe Seq(".git", ".hidden")
    entries.find(_.fileName == ".git").map(_.fileType) shouldBe Some(FileType.Directory)
  }

  test("list a name that looks like a drive as a file of the folder") {
    if IOPath.isWindows || FileSystem.isBrowser then
      skip("Windows names have no colon")
    val dir  = newDir("drive-names")
    val file = IOPath(dir.segments :+ "a:b", dir.isAbsolute)
    FileSystem.writeString(file, "hello")
    val entries = FileSystem.listInfo(dir)
    entries.map(e => e.path -> e.size) shouldBe Seq(file -> 5L)
  }

  test("report a missing path or a file as an empty list") {
    val dir  = newDir("empty")
    val file = dir / "file.txt"
    FileSystem.writeString(file, "data")

    FileSystem.listInfo(dir / "missing") shouldBe Seq.empty
    FileSystem.listInfo(file) shouldBe Seq.empty
    FileSystem.listInfo(newDir("no-children")) shouldBe Seq.empty
  }

  test("report permissions from the same read") {
    if IOPath.isWindows then
      skip("POSIX permissions are not available on Windows")
    val dir    = newDir("perms")
    val script = dir / "run.sh"
    val data   = dir / "data.txt"
    FileSystem.writeString(script, "#!/bin/sh\n")
    FileSystem.writeString(data, "data")
    FileSystem.setPermissions(script, PermSet("rwxr-xr-x"))
    FileSystem.setPermissions(data, PermSet("rw-r-----"))

    val entries = FileSystem.listInfo(dir).map(e => e.fileName -> e).toMap
    entries("run.sh").permissions shouldBe Some(PermSet("rwxr-xr-x"))
    entries("run.sh").isExecutable shouldBe true
    entries("data.txt").permissions shouldBe Some(PermSet("rw-r-----"))
    entries("data.txt").isExecutable shouldBe false
  }

  test("report symbolic links without following them") {
    if IOPath.isWindows then
      skip("Symlinks are not supported on Scala Native + Windows")
    val dir    = newDir("links")
    val target = newDir("link-target")
    FileSystem.writeString(target / "inside.txt", "inside")
    FileSystem.createSymlink(dir / "to-dir", target)
    FileSystem.createSymlink(dir / "dangling", dir / "missing")

    val entries = FileSystem.listInfo(dir)
    entries.map(e => e.fileName -> e.fileType) shouldBe
      Seq("dangling" -> FileType.SymbolicLink, "to-dir" -> FileType.SymbolicLink)
    entries.foreach(_.lastModified.isDefined shouldBe true)
  }

end FileSystemListInfoTest
