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

class WindowsFileNameTest extends UniTest:
  FileSystemInit.init()

  // java.nio.file.Path rejects a name that ends in white space, but NTFS allows this one
  test("list a file whose name ends in an ideographic space") {
    val dir  = FileSystem.createTempDirectory("file-name-test")
    val name = "memo\u3000"
    java.io.File(dir.path, name).createNewFile() shouldBe true

    FileSystem.listInfo(dir).map(e => e.fileName -> e.fileType) shouldBe Seq(name -> FileType.File)
    FileSystem.info(dir / name).fileType shouldBe FileType.File
  }

end WindowsFileNameTest
