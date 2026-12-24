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

import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*

/**
  * Recursive watches treat links like recursive listings: they report a link, but don't enter it.
  */
class IOWatchLinkTest extends UniTest:
  FileSystemInit.init()

  private type CreateLink = (IOPath, IOPath) => Unit

  private def mklink(kind: String)(link: IOPath, folder: IOPath): Unit =
    // mklink reads / as an option
    def windowsPath(p: IOPath) = p.path.replace('/', '\\')
    val result                 = IO.run(
      Seq("cmd", "/C", "mklink", kind, windowsPath(link), windowsPath(folder)),
      ProcessConfig.default
    )
    if result.exitCode != 0 then
      skip(s"mklink ${kind} failed. A symbolic link on Windows needs a permission")

  private val linkKinds: Seq[(String, CreateLink)] =
    if IOPath.isWindows then
      Seq("junction" -> mklink("/J"), "symbolic link" -> mklink("/D"))
    else
      Seq("symbolic link" -> ((link, folder) => FileSystem.createSymlink(link, folder)))

  private class Watched(root: IOPath):
    private val events  = CopyOnWriteArrayList[WatchEvent]()
    private val watcher =
      IOWatch.watch(root, WatchOptions(recursive = true, pollingIntervalMs = 100)) { event =>
        events.add(event)
      }

    private var marks = 0

    // Relative to the path given to watch
    def paths: Seq[String] =
      events.asScala.toSeq.map(_.path.relativeTo(root).posixPath).distinct.sorted

    def waitFor(path: String): Unit =
      val deadline = System.currentTimeMillis() + 15000
      while !paths.contains(path) && System.currentTimeMillis() < deadline do
        Thread.sleep(50)
      paths shouldContain path

    /** Returns after each watched folder was checked at least once */
    def settle(): Unit = (1 to 2).foreach { _ =>
      marks += 1
      val name = s"mark${marks}"
      FileSystem.writeString(root / name, "")
      waitFor(name)
    }

    def close(): Unit = watcher.close()

  end Watched

  private def withWatch(root: IOPath)(body: Watched => Unit): Unit =
    // The first poll must not take files of the setup for new ones
    Thread.sleep(1100)
    val watched = Watched(root)
    try body(watched)
    finally watched.close()

  linkKinds.foreach { (kind, createLink) =>
    test(s"a recursive watch does not enter a ${kind}") {
      val base    = FileSystem.createTempDirectory("watch-link-test")
      val root    = base / "root"
      val outside = base / "outside"
      FileSystem.createDirectory(outside / "sub")
      FileSystem.createDirectory(root / "plain")
      createLink(root / "linked", outside)
      createLink(root / "to-root", root)

      withWatch(root) { watched =>
        FileSystem.writeString(outside / "sub" / "a.txt", "a")
        FileSystem.writeString(root / "plain" / "b.txt", "b")
        watched.waitFor("plain/b.txt")
        watched.settle()
        watched.paths.filter(_.startsWith("linked/")) shouldBe Nil
        watched.paths.filter(_.startsWith("to-root/")) shouldBe Nil
      }
    }

    test(s"a recursive watch reports a new ${kind} without entering it") {
      val base    = FileSystem.createTempDirectory("watch-new-link-test")
      val root    = base / "root"
      val outside = base / "outside"
      FileSystem.createDirectory(outside)
      FileSystem.createDirectory(root)

      withWatch(root) { watched =>
        createLink(root / "linked", outside)
        FileSystem.createDirectory(root / "plain")
        watched.waitFor("linked")
        watched.waitFor("plain")
        watched.settle()
        FileSystem.writeString(outside / "a.txt", "a")
        FileSystem.writeString(root / "plain" / "b.txt", "b")
        watched.waitFor("plain/b.txt")
        watched.settle()
        watched.paths.filter(_.startsWith("linked/")) shouldBe Nil
      }
    }

    test(s"a recursive watch of a ${kind} watches its folder") {
      val base = FileSystem.createTempDirectory("watch-linked-root-test")
      val root = base / "root"
      val real = base / "real"
      FileSystem.createDirectory(real / "plain")
      createLink(root, real)

      withWatch(root) { watched =>
        FileSystem.writeString(real / "a.txt", "a")
        FileSystem.writeString(real / "plain" / "b.txt", "b")
        watched.waitFor("a.txt")
        watched.waitFor("plain/b.txt")
      }
    }
  }

end IOWatchLinkTest
