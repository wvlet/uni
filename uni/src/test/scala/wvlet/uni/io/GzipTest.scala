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

import wvlet.uni.io.FileSystemInit
import wvlet.uni.test.UniTest

class GzipTest extends UniTest:
  FileSystemInit.init()
  private lazy val tempDir = FileSystem.createTempDirectory("gzip-test")

  test("compress and decompress bytes") {
    val original   = "Hello, World! This is a test message for gzip compression.".getBytes("UTF-8")
    val compressed = Gzip.compress(original)
    val decompressed = Gzip.decompress(compressed)

    decompressed shouldBe original
    // Compressed should be different (and typically smaller for larger data)
    compressed shouldNotBe original
  }

  test("compress at a level") {
    val r        = scala.util.Random(2)
    val original = Array.fill(200000)((r.nextInt(6) * r.nextInt(6)).toByte)
    val sizes    = (Gzip.MinLevel to Gzip.MaxLevel).map { level =>
      val gz = Gzip.compress(original, level)
      java.util.Arrays.equals(Gzip.decompress(gz), original) shouldBe true
      gz.length
    }
    (sizes.last < sizes.head) shouldBe true
    Gzip.compress(original, 6).toSeq shouldBe Gzip.compress(original).toSeq
    Seq(0, 10, -1).foreach { level =>
      intercept[IllegalArgumentException] {
        Gzip.compress(original, level)
      }
    }
  }

  test("compress and decompress empty data") {
    val original     = Array.emptyByteArray
    val compressed   = Gzip.compress(original)
    val decompressed = Gzip.decompress(compressed)

    decompressed shouldBe original
  }

  test("compress and decompress large data") {
    val original     = ("A" * 10000).getBytes("UTF-8")
    val compressed   = Gzip.compress(original)
    val decompressed = Gzip.decompress(compressed)

    decompressed shouldBe original
    // Large repetitive data should compress well
    (compressed.length < original.length) shouldBe true
  }

  test("compress and decompress data past 64 KiB") {
    // Pseudo-random, so the compressed form is past 64 KiB too, the size where Windows Native zlib
    // calls broke before Scala Native 0.5.13 (see GzipCompat on Native)
    Seq(70000, 300000).foreach { n =>
      val r        = scala.util.Random(n)
      val original = Array.fill(n)(r.nextInt().toByte)
      (n, Gzip.decompress(Gzip.compress(original)).toSeq == original.toSeq) shouldBe (n, true)
    }
  }

  test("decompress every member of a multi-member stream") {
    val a = "first member ".getBytes("UTF-8")
    val b = ("second member " * 1000).getBytes("UTF-8")
    Gzip.decompress(Gzip.compress(a) ++ Gzip.compress(b)) shouldBe (a ++ b)
  }

  test("decompress whatever the length in the trailer suggests about the size") {
    val r      = scala.util.Random(5)
    val random = Array.fill(100000)(r.nextInt().toByte)
    // Over 4 times the input and 1 MiB, so the output array grows on the way to the trailer's length
    val repeated = Array.fill(6000000)('a'.toByte)
    val empty    = Array.emptyByteArray
    val short    = Array[Byte](1, 2, 3)
    // The trailer at the end has the length of the last member only
    Seq(
      Seq(random),
      Seq(repeated),
      Seq(random, short),
      Seq(repeated, short),
      Seq(random, empty),
      Seq(short, repeated),
      Seq(empty, empty)
    ).foreach { members =>
      val expected = members.flatten.toArray
      val gz       = members.flatMap(Gzip.compress(_)).toArray
      java.util.Arrays.equals(Gzip.decompress(gz), expected) shouldBe true
      java.util.Arrays.equals(Gzip.decompress(gz, expected.length), expected) shouldBe true
      if expected.nonEmpty then
        intercept[java.io.IOException] {
          Gzip.decompress(gz, expected.length - 1)
        }
    }
  }

  test("reject corrupt data with IOException on every platform") {
    val bad = Gzip.compress("hello".getBytes("UTF-8")).clone()
    bad(0) = 0
    intercept[java.io.IOException] {
      Gzip.decompress(bad)
    }
  }

  test("compressFile and decompressFile") {
    val originalPath   = tempDir / "original.txt"
    val compressedPath = tempDir / "original.txt.gz"
    val recoveredPath  = tempDir / "recovered.txt"

    val content = "File content for compression test.\nLine 2.\nLine 3."
    FileSystem.writeString(originalPath, content)

    Gzip.compressFile(originalPath, compressedPath)
    FileSystem.exists(compressedPath) shouldBe true

    Gzip.decompressFile(compressedPath, recoveredPath)
    FileSystem.exists(recoveredPath) shouldBe true

    val recovered = FileSystem.readString(recoveredPath)
    recovered shouldBe content
  }

  test("compressFile and decompressFile with String paths") {
    val originalPath   = (tempDir / "string-original.txt").posixPath
    val compressedPath = (tempDir / "string-original.txt.gz").posixPath
    val recoveredPath  = (tempDir / "string-recovered.txt").posixPath

    val content = "String-path round-trip."
    FileSystem.writeString(originalPath, content)

    Gzip.compressFile(originalPath, compressedPath)
    FileSystem.exists(compressedPath) shouldBe true

    Gzip.decompressFile(compressedPath, recoveredPath)
    FileSystem.readString(recoveredPath) shouldBe content
  }

  // Longer than one buffer
  private val fileContent = "0123456789" * 2000

  private def checkRefused(source: IOPath, target: IOPath): Unit =
    val before = FileSystem.readBytes(source).toSeq
    intercept[IOOperationException] {
      Gzip.compressFile(source, target)
    }
    intercept[IOOperationException] {
      Gzip.decompressFile(source, target)
    }
    FileSystem.readBytes(source).toSeq shouldBe before

  test("refuse to write a file onto itself") {
    val dir  = FileSystem.createTempDirectory("gzip-self-test")
    val text = dir / "a.txt"
    val gz   = dir / "b.gz"
    FileSystem.writeString(text, fileContent)
    Gzip.compressFile(text, gz)
    Seq(text, gz).foreach { file =>
      checkRefused(file, file)
      checkRefused(file, dir / ".." / dir.fileName / file.fileName)
    }
  }

  test("refuse to write a file onto itself through a link") {
    if IOPath.isWindows then
      skip("Symlinks need a permission on Windows")
    val dir = FileSystem.createTempDirectory("gzip-self-link-test")
    val gz  = dir / "real" / "a.gz"
    FileSystem.createDirectory(dir / "real")
    FileSystem.writeBytes(gz, Gzip.compress(fileContent.getBytes("UTF-8")))
    FileSystem.createSymlink(dir / "link.gz", gz)
    FileSystem.createSymlink(dir / "linked", dir / "real")
    IO.call("ln", gz.path, (dir / "hard.gz").path)
    Seq(dir / "link.gz", dir / "linked" / "a.gz", dir / "hard.gz").foreach { other =>
      checkRefused(other, gz)
      checkRefused(gz, other)
    }
  }

  test("keep the target when the source is missing") {
    val dir = FileSystem.createTempDirectory("gzip-missing-test")
    FileSystem.writeString(dir / "a.txt", "keep")
    intercept[java.io.IOException] {
      Gzip.compressFile(dir / "missing", dir / "a.txt")
    }
    FileSystem.readString(dir / "a.txt") shouldBe "keep"
  }

end GzipTest
