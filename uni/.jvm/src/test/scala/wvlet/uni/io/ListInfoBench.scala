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

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import wvlet.uni.log.LogSupport

/**
  * Compares the ways to read the size and time of every file in a tree, one thread each:
  *
  * {{{
  * ./sbt "uniJVM/Test/runMain wvlet.uni.io.ListInfoBench"
  * }}}
  *
  *   - list+info: `list` each folder, then `info` each child
  *   - listInfo: `listInfo` each folder
  *   - nio walk: `Files.walkFileTree`, which reads the attributes of each entry once
  */
object ListInfoBench extends LogSupport:
  private val filesPerFolder = 1000

  private def makeTree(root: IOPath, files: Int): Unit = (0 until files / filesPerFolder).foreach {
    d =>
      val dir = root / f"d${d}%04d"
      FileSystem.createDirectory(dir)
      (0 until filesPerFolder).foreach(i =>
        Files.write(Paths.get((dir / s"f${i}.txt").path), Array[Byte](1, 2, 3))
      )
  }

  private def listAndInfo(root: IOPath): Long =
    var total = 0L
    var level = Seq(root)
    while level.nonEmpty do
      val infos = level.flatMap(d =>
        FileSystem.list(d, ListOptions(includeHidden = true)).map(FileSystem.info)
      )
      total += infos.filter(_.isFile).map(_.size).sum
      level = infos.filter(_.isDirectory).map(_.path)
    total

  private def listInfo(root: IOPath): Long =
    var total = 0L
    var level = Seq(root)
    while level.nonEmpty do
      val infos = level.flatMap(FileSystem.listInfo)
      total += infos.filter(_.isFile).map(_.size).sum
      level = infos.filter(_.isDirectory).map(_.path)
    total

  private def nioWalk(root: IOPath): Long =
    var total = 0L
    Files.walkFileTree(
      Paths.get(root.path),
      new SimpleFileVisitor[Path]:
        override def visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
          total += attrs.size()
          FileVisitResult.CONTINUE
    )
    total

  // The median time of one scan, in milliseconds
  private def measure(rounds: Int)(body: => Long): Double =
    (0 until 3).foreach(_ => body)
    val samples = (0 until rounds).map { _ =>
      val start = System.nanoTime()
      body
      (System.nanoTime() - start) / 1e6
    }
    samples.sorted.apply(rounds / 2)

  def main(args: Array[String]): Unit =
    val sizes = args.headOption.map(_.split(",").toSeq.map(_.toInt)).getOrElse(Seq(10000, 100000))
    sizes.foreach { files =>
      val root = FileSystem.createTempDirectory("list-info-bench")
      try
        makeTree(root, files)
        val rounds =
          if files >= 100000 then
            5
          else
            15
        val expect = files * 3L
        Seq(
          "list+info" -> (() => listAndInfo(root)),
          "listInfo"  -> (() => listInfo(root)),
          "nio walk"  -> (() => nioWalk(root))
        ).foreach { (name, scan) =>
          require(scan() == expect, s"${name} read the wrong sizes")
          info(f"${files}%,d files, ${name}%-9s: ${measure(rounds)(scan())}%,8.1f ms")
        }
      finally
        FileSystem.deleteRecursively(root)
    }

end ListInfoBench
