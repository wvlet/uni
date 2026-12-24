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

import java.nio.file.Files
import java.nio.file.Paths

/** A move onto a non-empty folder can't rename, so it copies and then deletes the source. */
class MoveThroughLinkTest extends UniTest:
  FileSystemInit.init()

  private inline def requireSymlinkSupport(): Unit =
    if IOPath.isWindows then
      skip("Symlinks are not supported on Scala Native + Windows")

  private def hardLink(link: IOPath, file: IOPath): Unit = Files.createLink(
    Paths.get(link.path),
    Paths.get(file.path)
  )

  test("a folder moved onto one that links to its file keeps the content") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(source / "a.txt", "keep")
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(target / "a.txt", source / "a.txt")

    FileSystem.move(source, target, overwrite = true)
    FileSystem.exists(source) shouldBe false
    FileSystem.readString(target / "a.txt") shouldBe "keep"
  }

  test("a folder moved onto one that links to another file of the source keeps both files") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(source / "a.txt", "A")
    FileSystem.writeString(source / "b.txt", "B")
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(target / "a.txt", source / "b.txt")

    FileSystem.move(source, target, overwrite = true)
    FileSystem.exists(source) shouldBe false
    FileSystem.readString(target / "a.txt") shouldBe "A"
    FileSystem.readString(target / "b.txt") shouldBe "B"
  }

  test("a folder moved onto one with a hard link to another file of the source keeps both files") {
    // The copy order follows the folder listing, so link in both directions
    Seq("a.txt" -> "b.txt", "b.txt" -> "a.txt").foreach { (linked, other) =>
      val dir    = FileSystem.createTempDirectory("move-hard-link-test")
      val source = dir / "source"
      val target = dir / "target"
      Seq("a.txt", "b.txt").foreach(name => FileSystem.writeString(source / name, name))
      FileSystem.createDirectory(target)
      hardLink(target / linked, source / other)

      FileSystem.move(source, target, overwrite = true)
      FileSystem.exists(source) shouldBe false
      Seq("a.txt", "b.txt").foreach(name => FileSystem.readString(target / name) shouldBe name)
    }
  }

  test("a copy onto a hard link writes in place on Scala Native") {
    if !isScalaNative then
      skip("The JVM replaces the folder entry")
    val dir = FileSystem.createTempDirectory("copy-hard-link-test")
    FileSystem.writeString(dir / "source.txt", "new")
    FileSystem.writeString(dir / "file.txt", "old")
    hardLink(dir / "linked.txt", dir / "file.txt")

    FileSystem.copy(dir / "source.txt", dir / "linked.txt", CopyOptions(overwrite = true))
    FileSystem.readString(dir / "file.txt") shouldBe "new"
  }

  test("a file moved onto an empty folder keeps both on Scala Native") {
    if !isScalaNative then
      skip("The JVM replaces an empty folder")
    val dir = FileSystem.createTempDirectory("move-onto-folder-test")
    FileSystem.writeString(dir / "file.txt", "keep")
    FileSystem.createDirectory(dir / "folder")

    intercept[java.io.IOException] {
      FileSystem.move(dir / "file.txt", dir / "folder", overwrite = true)
    }
    FileSystem.isDirectory(dir / "folder") shouldBe true
    FileSystem.readString(dir / "file.txt") shouldBe "keep"
  }

  test("a folder with a link to a file of the target moves onto it") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.createDirectory(source)
    FileSystem.writeString(target / "a.txt", "keep")
    FileSystem.createSymlink(source / "a.txt", target / "a.txt")

    FileSystem.move(source, target, overwrite = true)
    FileSystem.exists(source) shouldBe false
    FileSystem.readString(target / "a.txt") shouldBe "keep"
  }

  test("a folder moved onto one that links to its folder keeps the content") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(source / "sub" / "a.txt", "keep")
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(target / "sub", source / "sub")

    intercept[IOOperationException] {
      FileSystem.move(source, target, overwrite = true)
    }
    FileSystem.readString(source / "sub" / "a.txt") shouldBe "keep"
  }

  test("a folder moved onto one that links to another folder of the source keeps the content") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(source / "sub" / "a.txt", "keep")
    FileSystem.writeString(source / "other" / "b.txt", "keep")
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(target / "sub", source / "other")

    intercept[IOOperationException] {
      FileSystem.move(source, target, overwrite = true)
    }
    FileSystem.readString(source / "sub" / "a.txt") shouldBe "keep"
    FileSystem.readString(source / "other" / "b.txt") shouldBe "keep"
  }

  test("a folder moved onto its parent keeps a subfolder of the same name") {
    val parent = FileSystem.createTempDirectory("move-link-test") / "a"
    val source = parent / "b"
    FileSystem.writeString(source / "b" / "c.txt", "keep")

    intercept[IOOperationException] {
      FileSystem.move(source, parent, overwrite = true)
    }
    FileSystem.readString(source / "b" / "c.txt") shouldBe "keep"
  }

  test("a folder moves onto one that links to the same folder outside of both") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(dir / "shared" / "a.txt", "keep")
    FileSystem.createDirectory(source)
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(source / "sub", dir / "shared")
    FileSystem.createSymlink(target / "sub", dir / "shared")

    FileSystem.move(source, target, overwrite = true)
    FileSystem.exists(source) shouldBe false
    FileSystem.readString(target / "sub" / "a.txt") shouldBe "keep"
  }

  test("a link to a folder moves onto the parent of the folder") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("move-link-test")
    val parent = dir / "a"
    FileSystem.writeString(parent / "b" / "b" / "c.txt", "keep")
    FileSystem.createSymlink(dir / "link", parent / "b")

    FileSystem.move(dir / "link", parent, overwrite = true)
    FileSystem.exists(dir / "link") shouldBe false
    FileSystem.readString(parent / "b" / "c.txt") shouldBe "keep"
    FileSystem.readString(parent / "b" / "b" / "c.txt") shouldBe "keep"
  }

end MoveThroughLinkTest
