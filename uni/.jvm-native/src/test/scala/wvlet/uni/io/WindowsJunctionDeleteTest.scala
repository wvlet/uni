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

import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.cloud.parquet.ParquetDatasetWriteOptions
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetWriteMode
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

case class DatedRow(id: Long, day: String) derives Weaver

class WindowsJunctionDeleteTest extends UniTest:
  FileSystemInit.init()

  private inline def requireWindows(): Unit =
    if !IOPath.isWindows then
      skip("Junctions exist only on Windows")

  private def createJunction(link: IOPath, target: IOPath): Unit = makeLink("/J", link, target)

  private def makeLink(kind: String, link: IOPath, target: IOPath): Unit =
    // mklink reads / as an option
    def windowsPath(p: IOPath) = p.path.replace('/', '\\')
    IO.call("cmd", "/C", "mklink", kind, windowsPath(link), windowsPath(target))

  // tree/joined is a junction to target, which holds files in two levels
  private def newTree(): (IOPath, IOPath) =
    val base   = FileSystem.createTempDirectory("junction-delete-test")
    val target = base / "target"
    val tree   = base / "tree"
    FileSystem.createDirectory(target / "nested")
    FileSystem.writeString(target / "keep.txt", "keep")
    FileSystem.writeString(target / "nested" / "keep.txt", "keep")
    FileSystem.createDirectory(tree)
    FileSystem.writeString(tree / "file.txt", "text")
    createJunction(tree / "joined", target)
    FileSystem.exists(tree / "joined" / "keep.txt") shouldBe true
    (tree, target)

  private def checkKept(target: IOPath): Unit =
    FileSystem.readString(target / "keep.txt") shouldBe "keep"
    FileSystem.readString(target / "nested" / "keep.txt") shouldBe "keep"

  test("deleteRecursively deletes a junction, not the files of its target") {
    requireWindows()
    val (tree, target) = newTree()
    FileSystem.deleteRecursively(tree) shouldBe true
    FileSystem.exists(tree) shouldBe false
    checkKept(target)
  }

  test("deleteRecursively of a junction itself keeps its target") {
    requireWindows()
    val (tree, target) = newTree()
    FileSystem.deleteRecursively(tree / "joined") shouldBe true
    FileSystem.listInfo(tree).map(_.fileName) shouldBe Seq("file.txt")
    checkKept(target)
  }

  test("deleteRecursively deletes a junction whose target was deleted before it") {
    requireWindows()
    val (tree, target) = newTree()
    FileSystem.createDirectory(tree / "a-target")
    createJunction(tree / "b-joined", tree / "a-target")
    FileSystem.deleteRecursively(tree) shouldBe true
    FileSystem.exists(tree) shouldBe false
    checkKept(target)
  }

  private def names(root: IOPath): Seq[String] =
    FileSystem.list(root, ListOptions(recursive = true)).map(_.relativeTo(root).posixPath).sorted

  test("a recursive list has a junction, not the files of its target") {
    requireWindows()
    val (tree, target) = newTree()
    FileSystem.createDirectory(tree / "a-target")
    createJunction(tree / "b-broken", tree / "a-target")
    FileSystem.deleteRecursively(tree / "a-target")
    names(tree) shouldBe Seq("b-broken", "file.txt", "joined")
    // The listed path itself may be a junction
    names(tree / "joined") shouldBe Seq("keep.txt", "nested", "nested/keep.txt")
    checkKept(target)
  }

  test("a recursive copy holds the files behind a junction") {
    requireWindows()
    val (tree, target) = newTree()
    val copied         = tree.parent.get / "copied"
    FileSystem.copy(tree, copied)
    names(copied) shouldBe
      Seq("file.txt", "joined", "joined/keep.txt", "joined/nested", "joined/nested/keep.txt")
    FileSystem.info(copied / "joined").fileType shouldBe FileType.Directory
    checkKept(target)
  }

  test("a recursive copy fails at a junction to a folder that holds it") {
    requireWindows()
    val (tree, _) = newTree()
    createJunction(tree / "to-tree", tree)
    intercept[IOOperationException] {
      FileSystem.copy(tree, tree.parent.get / "copied")
    }.getMessage shouldContain "to-tree"
  }

  test("a file copied onto itself through a junction keeps its content") {
    requireWindows()
    val (tree, target) = newTree()
    val overwrite      = CopyOptions(overwrite = true)
    val joined         = tree / "joined" / "keep.txt"
    FileSystem.copy(joined, target / "keep.txt", overwrite)
    FileSystem.copy(target / "keep.txt", joined, overwrite)
    checkKept(target)
    // Files of target/nested are met again through linked/nested
    val linked = tree.parent.get / "linked"
    FileSystem.createDirectory(linked)
    createJunction(linked / "nested", target / "nested")
    FileSystem.copy(target, linked, overwrite)
    checkKept(target)
    checkKept(linked)
  }

  test("a folder moved onto one with a junction to its folder keeps the content") {
    requireWindows()
    val (tree, target) = newTree()
    val moved          = tree.parent.get / "moved"
    FileSystem.createDirectory(moved)
    createJunction(moved / "nested", target / "nested")
    intercept[IOOperationException] {
      FileSystem.move(target, moved, overwrite = true)
    }
    checkKept(target)
  }

  test("a file copied onto its hard link keeps its content") {
    requireWindows()
    val (_, target) = newTree()
    val hard        = target / "hard.txt"
    makeLink("/H", hard, target / "keep.txt")
    FileSystem.copy(target / "keep.txt", hard, CopyOptions(overwrite = true))
    FileSystem.readString(hard) shouldBe "keep"
    checkKept(target)
  }

  test("a dataset reads the files behind a junction, and an overwrite doesn't replace them") {
    requireWindows()
    val base    = FileSystem.createTempDirectory("junction-dataset-test")
    val root    = base / "root"
    val outside = base / "outside"
    val rows    = Seq(DatedRow(1L, "a"), DatedRow(2L, "b"))
    val byDay   = ParquetDatasetWriteOptions.default.withPartitionBy("day")
    Parquet.writeDataset(root.path, rows, byDay)
    // cmd splits a path at =, so the junctions are above the partition folders
    FileSystem.createDirectory(outside)
    FileSystem.move(root / "day=b", outside / "day=b")
    createJunction(root / "linked", outside)
    createJunction(root / "to-root", root)

    def read(): Seq[DatedRow] =
      val ds = Parquet.dataset(root.path)
      try ds.readAs[DatedRow]().toSeq.sortBy(_.id)
      finally ds.close()
    read() shouldBe rows
    for (mode, row) <- Seq(
        ParquetWriteMode.Overwrite           -> rows.head,
        ParquetWriteMode.OverwritePartitions -> rows.last
      )
    do
      intercept[ParquetException] {
        Parquet.writeDataset(root.path, Seq(row), byDay.withMode(mode))
      }.getMessage shouldContain "a link leads to its folder"
      read() shouldBe rows
      FileSystem.exists(root / "_SUCCESS") shouldBe true
    Parquet.writeDataset(
      root.path,
      Seq(DatedRow(3L, "a")),
      byDay.withMode(ParquetWriteMode.OverwritePartitions)
    )
    read() shouldBe Seq(rows.last, DatedRow(3L, "a"))
  }

end WindowsJunctionDeleteTest
