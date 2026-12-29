package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.test.UniTest

import java.time.LocalDate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** Reads a local table in a loop while another thread commits to it */
class IcebergReadWhileCommittingTest extends UniTest with IcebergTableFixtures:
  FileSystemInit.init()

  private val Commits = 60
  private val Readers = 3

  private def sale(id: Long) = Seq(IcebergSale(id, s"item${id}", LocalDate.of(2026, 11, 20), None))

  private val append = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)
    .withMode(ParquetWriteMode.Append)

  test("a table can be read while another thread commits to it") {
    val root = newRoot()
    Parquet.writeDataset(root, sale(1), append)
    val failures = ConcurrentLinkedQueue[Throwable]()
    val reads    = AtomicInteger()
    val done     = AtomicBoolean()
    val readers  = (1 to Readers).map { i =>
      val t = Thread(() =>
        var seen = 0
        while !done.get do
          try
            // Commits append IDs in order, so a read sees the first n, and never fewer than before
            val found = ids(root)
            if found != (1L to found.size.toLong) || found.size < seen then
              failures.add(
                IllegalStateException(s"Read ${found.mkString(", ")} after ${seen} rows")
              )
            seen = found.size
          catch
            case e: Throwable =>
              failures.add(e)
          reads.incrementAndGet()
      )
      t.setName(s"iceberg-reader-${i}")
      t.start()
      t
    }
    try
      (2 to Commits).foreach(i => Parquet.writeDataset(root, sale(i), append))
    finally
      done.set(true)
      readers.foreach(_.join())
    debug(s"${reads.get} reads during ${Commits} commits")
    failures.asScala.map(_.toString).toSeq.distinct shouldBe Nil
    ids(root).size shouldBe Commits
  }

  test("a folder can be listed while another thread deletes files in it") {
    val root = IOPath.parse(newRoot())
    FileSystem.createDirectory(root)
    FileSystem.writeString(root / "kept", "kept")
    val done   = AtomicBoolean()
    val writer = Thread(() =>
      var round = 0
      while !done.get do
        round += 1
        val files = (1 to 20).map(i => root / s"${round}-${i}.tmp")
        files.foreach(FileSystem.writeString(_, "x"))
        files.foreach(FileSystem.deleteIfExists)
    )
    writer.start()
    try
      (1 to 500).foreach(_ =>
        ParquetDataset.listLocal(root).map(_.segments.last) shouldContain "kept"
      )
    finally
      done.set(true)
      writer.join()
  }

end IcebergReadWhileCommittingTest
