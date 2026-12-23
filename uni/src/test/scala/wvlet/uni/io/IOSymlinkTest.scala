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

end IOSymlinkTest
