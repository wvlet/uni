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

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class FileLockTest extends UniTest:
  FileSystemInit.init()

  private lazy val testDir: IOPath = FileSystem.createTempDirectory("file-lock-test")

  test("lock, release, and lock again") {
    val file = testDir / "basic" / "LOCK"
    val lock = FileSystem.tryLock(file)
    lock.isDefined shouldBe true
    lock.get.isHeld shouldBe true
    lock.get.path shouldBe file
    FileSystem.tryLock(file) shouldBe None
    lock.get.close()
    lock.get.isHeld shouldBe false
    val again = FileSystem.tryLock(file)
    again.isDefined shouldBe true
    again.get.close()
  }

  test("creates the lock file and its parents, and keeps the file after release") {
    val file = testDir / "nested" / "a" / "b" / "LOCK"
    FileSystem.exists(file) shouldBe false
    FileSystem.tryLock(file).get.close()
    FileSystem.isFile(file) shouldBe true
  }

  test("close twice releases once") {
    val file = testDir / "twice.lock"
    val lock = FileSystem.tryLock(file).get
    lock.close()
    val other = FileSystem.tryLock(file).get
    lock.close()
    // The second close of the old lock must not release the new one
    FileSystem.tryLock(file) shouldBe None
    other.close()
  }

  test("another spelling of a held path is the same lock") {
    val file = testDir / "spelling" / "LOCK"
    val lock = FileSystem.tryLock(file).get
    try FileSystem.tryLock(s"${testDir.path}/spelling/sub/../LOCK") shouldBe None
    finally lock.close()
  }

  test("a symlink to a held lock file is the same lock") {
    if IOPath.isWindows then
      skip("Symlinks need extra privileges on Windows")
    val file = testDir / "symlink" / "LOCK"
    val lock = FileSystem.tryLock(file).get
    try
      val link = testDir / "symlink" / "LINK"
      FileSystem.createSymlink(link, file)
      FileSystem.tryLock(link) shouldBe None
    finally
      lock.close()
  }

  test("a directory can't be locked") {
    val dir = testDir / "dir-lock"
    FileSystem.createDirectory(dir)
    val e = intercept[IOOperationException](FileSystem.tryLock(dir))
    e.code shouldBe FileErrorCode.IsDirectory
  }

  // A JVM in another process locks the same file with FileChannel.tryLock, so on Scala Native this
  // also checks that native and JVM locks exclude each other
  private def javaCommand: Option[String] =
    val exe =
      if IOPath.isWindows then
        "java.exe"
      else
        "java"
    val homes = Seq(Option(System.getProperty("java.home")), Option(System.getenv("JAVA_HOME")))
      .flatten
      .map(h => s"${h}/bin")
    val path = Option(System.getenv("PATH")).toSeq.flatMap(_.split(java.io.File.pathSeparator))
    (homes ++ path).map(dir => s"${dir}/${exe}").find(p => FileSystem.isFile(p))

  private val probeSource =
    """import java.nio.channels.FileChannel;
      |import java.nio.channels.FileLock;
      |import java.nio.file.Path;
      |import java.nio.file.StandardOpenOption;
      |
      |public class LockProbe {
      |  public static void main(String[] args) throws Exception {
      |    try (FileChannel c = FileChannel.open(Path.of(args[1]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      |      FileLock lock = c.tryLock();
      |      System.out.println(lock == null ? "held" : "locked");
      |      System.out.flush();
      |      // "hold" keeps the lock until stdin closes
      |      if (args[0].equals("hold")) System.in.read();
      |    }
      |  }
      |}
      |""".stripMargin

  private def startProbe(java: String, mode: String, file: IOPath): (Process, BufferedReader) =
    val src = testDir / "probe" / "LockProbe.java"
    if !FileSystem.exists(src) then
      FileSystem.writeString(src, probeSource)
    val p = IO.spawn(
      Seq(java, src.path, mode, file.path),
      ProcessConfig.default.withRedirectErrorToOutput(true)
    )
    (p, BufferedReader(InputStreamReader(p.stdout)))

  private def finish(p: Process): Unit =
    p.stdin.close()
    p.waitFor(60, TimeUnit.SECONDS) shouldBe true

  test("excludes another process") {
    val java = javaCommand.getOrElse(skip("No java command to run the other process"))
    val file = testDir / "process" / "LOCK"

    val lock = FileSystem.tryLock(file).get
    try
      val (p, out) = startProbe(java, "check", file)
      out.readLine() shouldBe "held"
      finish(p)
    finally
      lock.close()

    val (p, out) = startProbe(java, "hold", file)
    try
      out.readLine() shouldBe "locked"
      FileSystem.tryLock(file) shouldBe None
    finally
      finish(p)
    val after = FileSystem.tryLock(file)
    after.isDefined shouldBe true
    after.get.close()
  }

end FileLockTest
