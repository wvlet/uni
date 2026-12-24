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

/** The JVM and Scala Native must report links and other reparse points on Windows alike. */
class WindowsLinkTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("windows-link-test")

  private def newDir(name: String): IOPath =
    val dir = testDir / name
    FileSystem.createDirectory(dir)
    dir

  private inline def requireWindows(): Unit =
    if !IOPath.isWindows then
      skip("Junctions exist only on Windows")

  // mklink reads / as an option
  private def mklink(options: Seq[String], link: IOPath, target: IOPath): CommandResult =
    def windowsPath(p: IOPath) = p.path.replace('/', '\\')
    IO.run(
      Seq("cmd", "/C", "mklink") ++ options ++ Seq(windowsPath(link), windowsPath(target)),
      ProcessConfig.default
    )

  private def listedTypes(dir: IOPath): Seq[(String, FileType)] = FileSystem
    .listInfo(dir)
    .map(e => e.fileName -> e.fileType)

  test("report a junction as Other") {
    requireWindows()
    val target = newDir("junction-target")
    FileSystem.writeString(target / "inside.txt", "inside")
    val dir = newDir("junctions")
    FileSystem.createDirectory(dir / "folder")
    FileSystem.writeString(dir / "file.txt", "text")
    mklink(Seq("/J"), dir / "joined", target).exitCode shouldBe 0

    FileSystem.info(dir / "joined").fileType shouldBe FileType.Other
    FileSystem.info(dir / "folder").fileType shouldBe FileType.Directory
    FileSystem.info(dir / "file.txt").fileType shouldBe FileType.File
    // A path through the junction is an ordinary file
    FileSystem.info(dir / "joined" / "inside.txt").fileType shouldBe FileType.File
    listedTypes(dir) shouldBe
      Seq("file.txt" -> FileType.File, "folder" -> FileType.Directory, "joined" -> FileType.Other)
  }

  test("report the type of a file with a long path") {
    requireWindows()
    val dir = newDir("long") / ("a" * 120) / ("b" * 120)
    FileSystem.createDirectory(dir)
    FileSystem.writeString(dir / "file.txt", "text")

    FileSystem.info(dir / "file.txt").fileType shouldBe FileType.File
    FileSystem.info(dir).fileType shouldBe FileType.Directory
    listedTypes(dir) shouldBe Seq("file.txt" -> FileType.File)
  }

  test("list a junction whose target is gone") {
    requireWindows()
    val target = newDir("removed-target")
    val dir    = newDir("dangling-junction")
    mklink(Seq("/J"), dir / "joined", target).exitCode shouldBe 0
    FileSystem.delete(target) shouldBe true

    // info reads fields of the target, such as its owner
    FileSystem.info(dir / "joined").fileType shouldBe FileType.NotFound
    listedTypes(dir) shouldBe Seq("joined" -> FileType.Other)
  }

  test("report symbolic links as SymbolicLink") {
    requireWindows()
    val target = newDir("link-target")
    FileSystem.writeString(target / "inside.txt", "inside")
    val dir = newDir("links")
    if mklink(Seq("/D"), dir / "to-dir", target).exitCode != 0 then
      skip("Creating a symbolic link on Windows needs a permission")
    mklink(Nil, dir / "to-file", target / "inside.txt").exitCode shouldBe 0

    FileSystem.info(dir / "to-dir").fileType shouldBe FileType.SymbolicLink
    FileSystem.info(dir / "to-file").fileType shouldBe FileType.SymbolicLink
    listedTypes(dir) shouldBe
      Seq("to-dir" -> FileType.SymbolicLink, "to-file" -> FileType.SymbolicLink)
    // The size of the link itself, not of its target
    FileSystem.info(dir / "to-file").size shouldBe 0L
    FileSystem.listInfo(dir).map(_.size) shouldBe Seq(0L, 0L)
  }

  test("a copy or a move replaces a symbolic link at the target") {
    requireWindows()
    val overwrite = CopyOptions(overwrite = true)
    val dir       = newDir("replaced-links")
    val source    = dir / "source"
    val target    = dir / "target"
    val other     = dir / "other.txt"
    FileSystem.writeString(source / "a.txt", "A")
    FileSystem.writeString(source / "b.txt", "B")
    FileSystem.writeString(other, "other")
    FileSystem.createDirectory(target)
    if mklink(Nil, dir / "link.txt", other).exitCode != 0 then
      skip("Creating a symbolic link on Windows needs a permission")
    mklink(Nil, dir / "dangling.txt", dir / "missing.txt").exitCode shouldBe 0
    mklink(Nil, target / "a.txt", source / "b.txt").exitCode shouldBe 0

    Seq("link.txt", "dangling.txt").foreach { name =>
      val link = dir / name
      intercept[FileAlreadyExistsException](FileSystem.copy(source / "a.txt", link))
      intercept[FileAlreadyExistsException](FileSystem.move(source / "a.txt", link))
      FileSystem.copy(source / "a.txt", link, overwrite)
      listedTypes(dir).toMap.get(name) shouldBe Some(FileType.File)
      FileSystem.readString(link) shouldBe "A"
    }
    FileSystem.readString(other) shouldBe "other"
    FileSystem.exists(dir / "missing.txt") shouldBe false

    FileSystem.move(source, target, overwrite = true)
    FileSystem.exists(source) shouldBe false
    FileSystem.readString(target / "a.txt") shouldBe "A"
    FileSystem.readString(target / "b.txt") shouldBe "B"
  }

  test("a copy that can't read its source keeps a symbolic link at the target") {
    requireWindows()
    val dir    = newDir("unreadable-source")
    val source = dir / "source.txt"
    val other  = dir / "other.txt"
    val link   = dir / "link.txt"
    FileSystem.writeString(source, "secret")
    FileSystem.writeString(other, "other")
    if mklink(Nil, link, other).exitCode != 0 then
      skip("Creating a symbolic link on Windows needs a permission")
    // Everyone may still read the attributes, but not the data
    IO.call("icacls", source.path.replace('/', '\\'), "/deny", "*S-1-1-0:(RD)")
    intercept[java.io.IOException](FileSystem.readString(source))

    intercept[java.io.IOException](FileSystem.copy(source, link, CopyOptions(overwrite = true)))
    FileSystem.info(link).fileType shouldBe FileType.SymbolicLink
    FileSystem.readString(link) shouldBe "other"
  }

  test("a copy that can't read its source keeps the target file") {
    requireWindows()
    val dir    = newDir("unreadable-source-file")
    val source = dir / "source.txt"
    val target = dir / "target.txt"
    FileSystem.writeString(source, "secret")
    FileSystem.writeString(target, "keep")
    // Everyone may still read the attributes, but not the data
    IO.call("icacls", source.path.replace('/', '\\'), "/deny", "*S-1-1-0:(RD)")
    intercept[java.io.IOException](FileSystem.readString(source))

    intercept[java.io.IOException](FileSystem.copy(source, target, CopyOptions(overwrite = true)))
    FileSystem.readString(target) shouldBe "keep"
  }

end WindowsLinkTest
