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

class WindowsDrivePathTest extends UniTest:
  FileSystemInit.init()

  private inline def requireWindows(): Unit =
    if !IOPath.isWindows then
      skip("Drives exist only on Windows")

  test("list a drive-relative folder") {
    requireWindows()
    val drive = FileSystem.currentDirectory.segments.head
    val name  = s"uni-drive-path-test-${System.nanoTime()}"
    val dir   = IOPath.parse(s"${drive}${name}")
    try
      FileSystem.writeString(dir / "sub" / "file.txt", "text")
      // The same folder, by its absolute path
      FileSystem.exists(FileSystem.currentDirectory / name / "sub" / "file.txt") shouldBe true

      FileSystem.list(IOPath.parse(drive)).map(_.path) shouldContain s"${drive}${name}"
      FileSystem.listInfo(IOPath.parse(drive)).map(_.path.path) shouldContain s"${drive}${name}"

      val listed = FileSystem.list(dir, ListOptions(recursive = true))
      listed.map(_.posixPath).sorted shouldBe
        Seq(s"${drive}${name}/sub", s"${drive}${name}/sub/file.txt")
      FileSystem.readString(listed.maxBy(_.segmentCount)) shouldBe "text"
    finally
      FileSystem.deleteRecursively(dir)
  }

  test("list the current folder of drive C") {
    requireWindows()
    val listed = FileSystem.list(IOPath.parse("C:"))
    listed.nonEmpty shouldBe true
    listed.filter(_.isAbsolute) shouldBe Nil
  }

end WindowsDrivePathTest
