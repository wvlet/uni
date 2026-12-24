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

/** A move onto a non-empty folder can't rename, so it copies and then deletes the source. */
class MoveThroughLinkTest extends UniTest:
  FileSystemInit.init()

  private inline def requireSymlinkSupport(): Unit =
    if IOPath.isWindows then
      skip("Symlinks are not supported on Scala Native + Windows")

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

end MoveThroughLinkTest
