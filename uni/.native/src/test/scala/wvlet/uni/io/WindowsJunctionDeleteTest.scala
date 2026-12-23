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

class WindowsJunctionDeleteTest extends UniTest:
  FileSystemInit.init()

  test("deleteRecursively deletes a junction, not the files of its target") {
    if !IOPath.isWindows then
      skip("Junctions exist only on Windows")
    val base   = FileSystem.createTempDirectory("junction-delete-test")
    val target = base / "target"
    val tree   = base / "tree"
    FileSystem.createDirectory(target)
    FileSystem.writeString(target / "keep.txt", "keep")
    FileSystem.createDirectory(tree)
    FileSystem.writeString(tree / "file.txt", "text")
    // mklink reads / as an option
    def windowsPath(p: IOPath) = p.path.replace('/', '\\')
    IO.call("cmd", "/C", "mklink", "/J", windowsPath(tree / "joined"), windowsPath(target))

    FileSystem.deleteRecursively(tree) shouldBe true
    FileSystem.exists(tree) shouldBe false
    FileSystem.readString(target / "keep.txt") shouldBe "keep"
  }

end WindowsJunctionDeleteTest
