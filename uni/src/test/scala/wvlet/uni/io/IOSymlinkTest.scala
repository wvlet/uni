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

class IOSymlinkTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("symlink-test")

  // Scala Native on Windows has no POSIX symlink support: FileSystem.createSymlink / readSymlink
  // throw UnsupportedOperationException there by design (MSVC's CRT exports no `symlink`/`readlink`).
  // `inline` so `skip`'s TestSource resolves to the calling test, not this helper.
  private inline def requireSymlinkSupport(): Unit =
    if IOPath.isWindows then
      skip("Symlinks are not supported on Scala Native + Windows")

  test("createSymlink and readSymlink for a file") {
    requireSymlinkSupport()
    val target = testDir / "target.txt"
    val link   = testDir / "link.txt"

    FileSystem.writeString(target, "hello symlink")
    FileSystem.createSymlink(link, target)

    FileSystem.exists(link) shouldBe true
    FileSystem.readString(link) shouldBe "hello symlink"
    FileSystem.readSymlink(link) shouldBe target
  }

  test("info reports SymbolicLink type") {
    requireSymlinkSupport()
    val target = testDir / "info-target.txt"
    val link   = testDir / "info-link.txt"

    FileSystem.writeString(target, "data")
    FileSystem.createSymlink(link, target)

    val fi = FileSystem.info(link)
    fi.fileType shouldBe FileType.SymbolicLink
  }

  test("createSymlink for a directory") {
    requireSymlinkSupport()
    val targetDir = testDir / "target-dir"
    val linkDir   = testDir / "link-dir"

    FileSystem.createDirectory(targetDir)
    FileSystem.writeString(targetDir / "file.txt", "content")
    FileSystem.createSymlink(linkDir, targetDir)

    FileSystem.exists(linkDir) shouldBe true
    FileSystem.isDirectory(linkDir) shouldBe true
    FileSystem.readSymlink(linkDir) shouldBe targetDir
  }

  test("list the folder that a symbolic link points to, under the link's path") {
    requireSymlinkSupport()
    val target = testDir / "listed-dir"
    FileSystem.writeString(target / "a.txt", "a")
    FileSystem.writeString(target / "sub" / "b.txt", "b")
    val link  = testDir / "listed-link"
    val chain = testDir / "listed-link-to-link"
    FileSystem.createSymlink(link, target)
    FileSystem.createSymlink(chain, link)

    Seq(link, chain).foreach { root =>
      FileSystem.list(root).map(_.path).sorted shouldBe
        Seq(root / "a.txt", root / "sub").map(_.path)
      FileSystem.list(root, ListOptions(recursive = true)).map(_.path).sorted shouldBe
        Seq(root / "a.txt", root / "sub", root / "sub" / "b.txt").map(_.path)
    }
  }

  // tree/ holds links; outside/ sits next to it and must survive
  private def newLinkedTree(name: String): (IOPath, IOPath) =
    val tree    = testDir / name / "tree"
    val outside = testDir / name / "outside"
    FileSystem.createDirectory(tree / "sub")
    FileSystem.createDirectory(outside / "nested")
    FileSystem.writeString(tree / "sub" / "inside.txt", "inside")
    FileSystem.writeString(outside / "keep.txt", "keep")
    FileSystem.writeString(outside / "nested" / "keep.txt", "keep")
    (tree, outside)

  private def checkKept(outside: IOPath): Unit =
    FileSystem.readString(outside / "keep.txt") shouldBe "keep"
    FileSystem.readString(outside / "nested" / "keep.txt") shouldBe "keep"

  test("deleteRecursively deletes links, not what they point to") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("delete-tree")
    FileSystem.createSymlink(tree / "to-dir", outside)
    FileSystem.createSymlink(tree / "sub" / "to-file", outside / "keep.txt")
    FileSystem.createSymlink(tree / "sub" / "dangling", outside / "missing")

    FileSystem.deleteRecursively(tree) shouldBe true
    FileSystem.exists(tree) shouldBe false
    checkKept(outside)
  }

  test("deleteRecursively of a link to a directory deletes only the link") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("delete-link")
    val link            = tree / "to-dir"
    FileSystem.createSymlink(link, outside)

    FileSystem.deleteRecursively(link) shouldBe true
    FileSystem.info(link).fileType shouldBe FileType.NotFound
    checkKept(outside)
  }

  private def names(root: IOPath): Seq[String] =
    FileSystem
      .list(root, ListOptions(recursive = true, includeHidden = true))
      .map(_.relativeTo(root).posixPath)
      .sorted

  test("a recursive list has the links below its root, not what they point to") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("list-links")
    FileSystem.createSymlink(tree / "to-dir", outside)
    FileSystem.createSymlink(tree / "sub" / "to-file", outside / "keep.txt")
    FileSystem.createSymlink(tree / "sub" / "dangling", outside / "missing")
    FileSystem.createSymlink(tree / "sub" / "to-parent", tree)
    val listed = Seq(
      "sub",
      "sub/dangling",
      "sub/inside.txt",
      "sub/to-file",
      "sub/to-parent",
      "to-dir"
    )
    names(tree) shouldBe listed

    val link = testDir / "list-links" / "to-tree"
    FileSystem.createSymlink(link, tree)
    names(link) shouldBe listed
  }

  test("a recursive copy holds the files of linked folders") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("copy-links")
    FileSystem.createSymlink(tree / "to-dir", outside)
    FileSystem.createSymlink(tree / "sub" / "to-same-dir", outside)
    FileSystem.createSymlink(tree / "sub" / "to-file", outside / "keep.txt")
    val link = testDir / "copy-links" / "to-tree"
    FileSystem.createSymlink(link, tree)

    Seq(tree -> "copied", link -> "copied-link").foreach { (source, name) =>
      val copied = testDir / "copy-links" / name
      FileSystem.copy(source, copied)
      names(copied) shouldBe
        Seq(
          "sub",
          "sub/inside.txt",
          "sub/to-file",
          "sub/to-same-dir",
          "sub/to-same-dir/keep.txt",
          "sub/to-same-dir/nested",
          "sub/to-same-dir/nested/keep.txt",
          "to-dir",
          "to-dir/keep.txt",
          "to-dir/nested",
          "to-dir/nested/keep.txt"
        )
      FileSystem.info(copied / "to-dir").fileType shouldBe FileType.Directory
      FileSystem.info(copied / "sub" / "to-file").fileType shouldBe FileType.File
      FileSystem.readString(copied / "to-dir" / "nested" / "keep.txt") shouldBe "keep"
    }
    checkKept(outside)
  }

  test("a recursive copy fails at a link to a folder that holds it") {
    requireSymlinkSupport()
    val (tree, _) = newLinkedTree("copy-cycle")
    FileSystem.createSymlink(tree / "sub" / "to-parent", tree)
    val e = intercept[IOOperationException] {
      FileSystem.copy(tree, testDir / "copy-cycle" / "copied")
    }
    e.getMessage shouldContain "to-parent"
  }

  test("a recursive copy fails when a link leads to its target") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("copy-target")
    FileSystem.createSymlink(tree / "to-dir", outside)
    val e = intercept[IOOperationException] {
      FileSystem.copy(tree, outside / "copied")
    }
    e.getMessage shouldContain "copied"
    checkKept(outside)
  }

  test("a recursive copy fails when a link leads to a folder it writes") {
    requireSymlinkSupport()
    val source = testDir / "copy-into-target" / "source"
    val target = testDir / "copy-into-target" / "target"
    FileSystem.createDirectory(source / "x")
    FileSystem.createDirectory(target / "x")
    FileSystem.createSymlink(source / "x" / "y", target / "x")
    intercept[IOOperationException] {
      FileSystem.copy(source, target)
    }
    FileSystem.exists(target / "x" / "y" / "y") shouldBe false
  }

  test("a recursive copy fails when the target is in the source") {
    val source = testDir / "copy-inside"
    FileSystem.writeString(source / "a.txt", "a")
    intercept[IOOperationException] {
      FileSystem.copy(source, source / "backup")
    }
    intercept[IOOperationException] {
      FileSystem.copy(source, source, CopyOptions(overwrite = true))
    }
    FileSystem.readString(source / "a.txt") shouldBe "a"
  }

  test("copy a folder into its parent, and one whose name starts with the target's") {
    val parent = testDir / "copy-to-parent"
    FileSystem.writeString(parent / "source" / "sub" / "a.txt", "a")
    FileSystem.writeString(parent / "source-2" / "b.txt", "b")
    FileSystem.copy(parent / "source", parent)
    FileSystem.readString(parent / "sub" / "a.txt") shouldBe "a"
    FileSystem.copy(parent / "source-2", parent / "source")
    FileSystem.readString(parent / "source" / "b.txt") shouldBe "b"
  }

  test("a recursive copy fails at a link to nothing") {
    requireSymlinkSupport()
    val (tree, outside) = newLinkedTree("copy-dangling")
    FileSystem.createSymlink(tree / "sub" / "dangling", outside / "missing")
    intercept[java.io.IOException] {
      FileSystem.copy(tree, testDir / "copy-dangling" / "copied")
    }
  }

  private val overwrite = CopyOptions(overwrite = true)

  // Longer than one copy buffer
  private val content = "0123456789" * 2000

  test("a file copied onto itself keeps its content") {
    val file = testDir / "copy-self" / "a.txt"
    FileSystem.writeString(file, content)
    FileSystem.copy(file, file, overwrite)
    FileSystem.copy(file, testDir / "copy-self" / ".." / "copy-self" / "a.txt", overwrite)
    FileSystem.readString(file) shouldBe content
  }

  test("a file copied onto itself through a link keeps its content") {
    requireSymlinkSupport()
    val dir  = testDir / "copy-self-link"
    val file = dir / "real" / "a.txt"
    FileSystem.writeString(file, content)

    def check(source: IOPath, target: IOPath): Unit =
      FileSystem.copy(source, target, overwrite)
      Seq(file, source, target).foreach(p => FileSystem.readString(p) shouldBe content)

    val link = dir / "link.txt"
    FileSystem.createSymlink(link, file)
    check(link, file)
    FileSystem.info(link).fileType shouldBe FileType.SymbolicLink
    check(file, link)

    val chain  = dir / "chain.txt"
    val middle = dir / "middle.txt"
    FileSystem.createSymlink(middle, file)
    FileSystem.createSymlink(chain, middle)
    check(chain, file)
    check(file, chain)

    val linkedDir = dir / "linked"
    FileSystem.createSymlink(linkedDir, dir / "real")
    check(linkedDir / "a.txt", file)
    check(file, linkedDir / "a.txt")
  }

  test("a file copied onto its hard link keeps its content") {
    requireSymlinkSupport()
    val dir  = testDir / "copy-hard-link"
    val file = dir / "a.txt"
    val hard = dir / "b.txt"
    FileSystem.writeString(file, content)
    IO.call("ln", file.path, hard.path)
    FileSystem.copy(file, hard, overwrite)
    FileSystem.readString(file) shouldBe content
    FileSystem.readString(hard) shouldBe content
  }

  test("a recursive copy that meets the same file through a link keeps its content") {
    requireSymlinkSupport()
    val dir    = testDir / "copy-folder-self-link"
    val source = dir / "source"
    val target = dir / "target"
    FileSystem.writeString(source / "to-source.txt", content)
    FileSystem.writeString(source / "sub" / "a.txt", content)
    FileSystem.writeString(target / "to-target.txt", content)
    FileSystem.createSymlink(source / "to-target.txt", target / "to-target.txt")
    FileSystem.createSymlink(target / "to-source.txt", source / "to-source.txt")
    FileSystem.createSymlink(target / "sub", source / "sub")

    FileSystem.copy(source, target, overwrite)
    for
      root <- Seq(source, target)
      name <- Seq("to-source.txt", "to-target.txt", "sub/a.txt")
    do
      FileSystem.readString(root / name) shouldBe content
  }

  /** `link` is now a file of its own, and `pointedTo` was not written to */
  private def checkReplaced(link: IOPath, pointedTo: IOPath): Unit =
    FileSystem.info(link).fileType shouldBe FileType.File
    FileSystem.readString(link) shouldBe content
    FileSystem.readString(pointedTo) shouldBe "other"

  test("a copy replaces a link at the target, not the file it points to") {
    requireSymlinkSupport()
    val dir    = testDir / "copy-onto-link"
    val source = dir / "source.txt"
    val other  = dir / "other.txt"
    val link   = dir / "link.txt"
    val chain  = dir / "chain.txt"
    FileSystem.writeString(source, content)
    FileSystem.writeString(other, "other")
    FileSystem.createSymlink(link, other)
    FileSystem.createSymlink(chain, link)

    FileSystem.copy(source, chain, overwrite)
    checkReplaced(chain, other)
    FileSystem.readSymlink(link) shouldBe other
    FileSystem.copy(source, link, overwrite)
    checkReplaced(link, other)
  }

  test("a copy replaces a link to nothing, and doesn't create the missing file") {
    requireSymlinkSupport()
    val dir    = testDir / "copy-onto-dangling"
    val source = dir / "source.txt"
    val link   = dir / "link.txt"
    FileSystem.writeString(source, content)
    FileSystem.createSymlink(link, dir / "missing.txt")

    FileSystem.copy(source, link, overwrite)
    FileSystem.info(link).fileType shouldBe FileType.File
    FileSystem.readString(link) shouldBe content
    FileSystem.exists(dir / "missing.txt") shouldBe false
  }

  test("a copy replaces a link to a folder") {
    requireSymlinkSupport()
    val dir  = testDir / "copy-onto-folder-link"
    val file = dir / "folder" / "a.txt"
    val link = dir / "link"
    FileSystem.writeString(file, content)
    FileSystem.createSymlink(link, dir / "folder")

    // The source leads through the link that the copy replaces
    FileSystem.copy(link / "a.txt", link, overwrite)
    FileSystem.info(link).fileType shouldBe FileType.File
    FileSystem.readString(link) shouldBe content
    FileSystem.readString(file) shouldBe content
  }

  test("a recursive copy replaces the links to files in the target") {
    requireSymlinkSupport()
    val dir    = testDir / "copy-folder-onto-links"
    val source = dir / "source"
    val target = dir / "target"
    val other  = dir / "other.txt"
    FileSystem.writeString(source / "a.txt", content)
    FileSystem.writeString(source / "sub" / "b.txt", content)
    FileSystem.writeString(other, "other")
    FileSystem.createDirectory(target / "sub")
    FileSystem.createSymlink(target / "a.txt", other)
    FileSystem.createSymlink(target / "sub" / "b.txt", dir / "missing.txt")

    FileSystem.copy(source, target, overwrite)
    checkReplaced(target / "a.txt", other)
    FileSystem.readString(target / "sub" / "b.txt") shouldBe content
    FileSystem.exists(dir / "missing.txt") shouldBe false
  }

  test("a link copied onto itself stays a link") {
    requireSymlinkSupport()
    val dir  = testDir / "copy-link-self"
    val file = dir / "a.txt"
    val link = dir / "link.txt"
    FileSystem.writeString(file, content)
    FileSystem.createSymlink(link, file)
    FileSystem.copy(link, link, overwrite)
    FileSystem.readSymlink(link) shouldBe file
    FileSystem.readString(link) shouldBe content
  }

  test("without overwrite, a copy or a move keeps a link at the target") {
    requireSymlinkSupport()
    val dir    = testDir / "no-overwrite"
    val source = dir / "source"
    val other  = dir / "other.txt"
    FileSystem.writeString(source / "a.txt", content)
    FileSystem.writeString(other, "other")

    Seq(other, dir / "missing.txt").foreach { pointedTo =>
      val target = dir / s"target-${pointedTo.fileName}"
      val link   = target / "a.txt"
      FileSystem.createDirectory(target)
      FileSystem.createSymlink(link, pointedTo)
      intercept[FileAlreadyExistsException](FileSystem.copy(source / "a.txt", link))
      intercept[FileAlreadyExistsException](FileSystem.copy(source, target))
      intercept[FileAlreadyExistsException](FileSystem.move(source / "a.txt", link))
      FileSystem.readSymlink(link) shouldBe pointedTo
    }
    FileSystem.readString(source / "a.txt") shouldBe content
    FileSystem.readString(other) shouldBe "other"
    FileSystem.exists(dir / "missing.txt") shouldBe false
  }

  test("a copy that can't read its source keeps the target") {
    requireSymlinkSupport()
    val dir    = testDir / "unreadable-source"
    val secret = dir / "secret.txt"
    val other  = dir / "other.txt"
    val link   = dir / "link.txt"
    FileSystem.writeString(secret, content)
    FileSystem.writeString(other, "other")
    FileSystem.createSymlink(link, other)

    intercept[NoSuchFileException](FileSystem.copy(dir / "missing.txt", link, overwrite))
    FileSystem.setPermissions(secret, PermSet(0))
    // root reads the file anyway
    if scala.util.Try(FileSystem.readString(secret)).isFailure then
      Seq(link, other).foreach { target =>
        intercept[IOOperationException](FileSystem.copy(secret, target, overwrite))
      }
    FileSystem.readSymlink(link) shouldBe other
    FileSystem.readString(other) shouldBe "other"
  }

end IOSymlinkTest
