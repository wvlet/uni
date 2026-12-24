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

class NativeSelfCopyTest extends UniTest:
  FileSystemInit.init()

  private inline def requireSymlinkSupport(): Unit =
    if IOPath.isWindows then
      skip("Symlinks are not supported on Scala Native + Windows")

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

  test("a link copied onto the link that it points to keeps the content") {
    requireSymlinkSupport()
    val dir  = FileSystem.createTempDirectory("copy-link-chain-test")
    val file = dir / "a.txt"
    FileSystem.writeString(file, "keep")
    FileSystem.createSymlink(dir / "middle.txt", file)
    FileSystem.createSymlink(dir / "chain.txt", dir / "middle.txt")

    FileSystem.copy(dir / "chain.txt", dir / "middle.txt", CopyOptions(overwrite = true))
    Seq("a.txt", "middle.txt", "chain.txt").foreach { name =>
      FileSystem.readString(dir / name) shouldBe "keep"
    }
  }

  test("a link reached through two paths stays a link") {
    requireSymlinkSupport()
    val dir    = FileSystem.createTempDirectory("copy-same-link-test")
    val source = dir / "source"
    val target = dir / "target"
    val link   = source / "sub" / "link.txt"
    FileSystem.writeString(dir / "a.txt", "keep")
    FileSystem.createDirectory(source / "sub")
    FileSystem.createDirectory(target)
    FileSystem.createSymlink(link, dir / "a.txt")
    FileSystem.createSymlink(target / "sub", source / "sub")

    val overwrite = CopyOptions(overwrite = true)
    FileSystem.copy(link, link, overwrite)
    FileSystem.copy(source, target, overwrite)
    intercept[IOOperationException] {
      FileSystem.move(source, target, overwrite = true)
    }
    FileSystem.readSymlink(link) shouldBe dir / "a.txt"
    FileSystem.readString(link) shouldBe "keep"
  }

end NativeSelfCopyTest
