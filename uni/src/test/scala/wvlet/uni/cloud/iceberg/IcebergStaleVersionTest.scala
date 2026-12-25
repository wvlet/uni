package wvlet.uni.cloud.iceberg

import wvlet.uni.cloud.parquet.*
import wvlet.uni.cloud.storage.ObjectInfo
import wvlet.uni.cloud.storage.ObjectOutputStream
import wvlet.uni.cloud.storage.ObjectUri
import wvlet.uni.io.FileSystem
import wvlet.uni.io.FileSystemInit
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import java.time.LocalDate

/**
  * An expiry deletes old metadata versions, so a writer that is slow to commit can create one of
  * them again. Such a commit isn't the table's newest version, and nobody would read it
  */
class IcebergStaleVersionTest extends UniTest:
  FileSystemInit.init()

  private var dirs: List[IOPath] = Nil

  override protected def afterAll: Unit = dirs.foreach(FileSystem.deleteRecursively)

  private def newRoot(): String =
    val root = FileSystem.createTempDirectory("uni-iceberg-stale")
    dirs = root :: dirs
    root.resolve("sales").path

  private val asIceberg = ParquetDatasetWriteOptions
    .default
    .withTableFormat(ParquetTableFormat.Iceberg)

  private val append = asIceberg.withMode(ParquetWriteMode.Append)
  private val day    = LocalDate.of(2026, 11, 20)

  private def sale(id: Long) = Seq(IcebergSale(id, s"item${id}", day, None))

  private def idsOf(root: String): Seq[Long] =
    val ds = Parquet.dataset(root)
    try ds.readAs[IcebergSale]().toSeq.map(_.id).sorted
    finally ds.close()

  private def exists(root: String, version: Int): Boolean = FileSystem.exists(
    IOPath.parse(s"${root}/metadata/v${version}.metadata.json")
  )

  // Versions 2 to 4, then an expiry that deletes all versions before 4
  private def appendAndExpire(root: String): Unit =
    (2 to 4).foreach { i =>
      Parquet.writeDataset(root, sale(i), append)
      // An expiry deletes the versions that are older than the kept snapshot's millisecond
      val now = System.currentTimeMillis()
      while System.currentTimeMillis() < now + 3 do
        (
      )
    }
    Iceberg.expireSnapshots(root, retainLast = 1) shouldBe 3
    exists(root, 2) shouldBe false
    exists(root, 5) shouldBe true

  test("an append that commits after an expiry lands on the newest version") {
    val root = newRoot()
    Parquet.writeDataset(root, sale(1), asIceberg)
    val w = Parquet.newDatasetWriter[IcebergSale](root, append)
    w.writeAll(sale(9))
    appendAndExpire(root)
    w.close()
    idsOf(root) shouldBe Seq(1L, 2L, 3L, 4L, 9L)
    exists(root, 2) shouldBe false
  }

  test("a replace that expects a snapshot conflicts after an expiry") {
    val root = newRoot()
    Parquet.writeDataset(root, sale(1), asIceberg)
    val read =
      val ds = Parquet.dataset(root)
      try ds.snapshotId
      finally ds.close()
    val w = Parquet.newDatasetWriter[IcebergSale](
      root,
      asIceberg.withMode(ParquetWriteMode.Overwrite).withExpectedSnapshot(read)
    )
    w.writeAll(sale(9))
    appendAndExpire(root)
    intercept[IcebergSnapshotConflict](w.close())
    idsOf(root) shouldBe Seq(1L, 2L, 3L, 4L)
  }

  private val bucketRoot = "s3://bucket/sales"
  private val metaDir    = s"${bucketRoot}/metadata/"

  private def idsAsync(store: MemoryObjectStore) = Parquet
    .datasetAsync(store, bucketRoot)
    .flatMap(_.readAllAsync[IcebergSale]())
    .map(_.map(_.id).sorted)

  private def copy(from: MemoryObjectStore, to: MemoryObjectStore): Unit = from
    .keys(s"${bucketRoot}/")
    .foreach(k => to.putObject(k, from.getObject(k).get))

  // Before the create of version 2: others committed versions 2 to 4, and version 2 is gone
  private def otherCommits(store: MemoryObjectStore) =
    val other = MemoryObjectStore()
    copy(store, other)
    (2 to 4)
      .foldLeft(Rx.single(()))((rx, i) =>
        rx.flatMap(_ => Parquet.writeDatasetAsync(other, bucketRoot, sale(i), append).map(_ => ()))
      )
      .map { _ =>
        store.beforeCreate =
          uri =>
            if uri.toString.endsWith("/v2.metadata.json") then
              store.beforeCreate = _ => ()
              other
                .keys(s"${bucketRoot}/")
                .filterNot(_ == uri.toString)
                .foreach(k => store.putObject(k, other.getObject(k).get))
        other
      }

  test("a commit that creates a deleted version again is not reported as committed") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), asIceberg)
      .flatMap(_ => otherCommits(store))
      .flatMap { _ =>
        Parquet.writeDatasetAsync(store, bucketRoot, sale(9), append).map(_ => ())
      }
      // Version 4 records when version 2 was written, so the writer sees that it wasn't its own
      .flatMap(_ => idsAsync(store))
      .map { ids =>
        ids shouldBe Seq(1L, 2L, 3L, 4L, 9L)
        String(store.getObject(s"${metaDir}version-hint.text").get) shouldBe "5"
      }
  }

  test("a commit whose version left the metadata log fails, and keeps its files") {
    val store = MemoryObjectStore()
    var files = Set.empty[String]
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), asIceberg)
      .flatMap(_ => otherCommits(store))
      .flatMap { other =>
        val v4  = s"${metaDir}v4.metadata.json"
        val old = String(other.getObject(v4).get)
        // As an expiry leaves it
        val log = """"metadata-log":\[[^\]]*\]""".r
        log.findFirstIn(old).isDefined shouldBe true
        other.putObject(v4, log.replaceFirstIn(old, "\"metadata-log\":[]").getBytes)
        files = other.keys(s"${bucketRoot}/data/").toSet
        Parquet
          .writeDatasetAsync(store, bucketRoot, sale(9), append)
          .map(_ => fail("the commit should fail"))
          .recover { case e: ParquetException =>
            e.getMessage shouldContain "may have"
          }
      }
      .flatMap(_ => idsAsync(store))
      .map { ids =>
        ids shouldBe Seq(1L, 2L, 3L, 4L)
        // It can't tell whether the commit landed, so its data file stays
        (store.keys(s"${bucketRoot}/data/").toSet -- files).size shouldBe 1
        String(store.getObject(s"${metaDir}version-hint.text").get) shouldBe "4"
      }
  }

  test("a commit that others built on right away is committed") {
    val store = MemoryObjectStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), asIceberg)
      .flatMap { _ =>
        store.afterCreate =
          uri =>
            store.afterCreate = _ => ()
            // Another writer's version 3, which has this write's snapshot
            store.putObject(s"${metaDir}v3.metadata.json", store.getObject(uri.toString).get)
        Parquet.writeDatasetAsync(store, bucketRoot, sale(9), append)
      }
      .flatMap(_ => idsAsync(store))
      .map { ids =>
        ids shouldBe Seq(1L, 9L)
        // The write didn't commit a second time
        store.getObject(s"${metaDir}v4.metadata.json") shouldBe None
      }
  }

  // After the create of version 2: another writer commits version 3 without rows, and an expiry
  // leaves only its snapshot, which reads the files of version 2
  private def expireAfterCreate(store: MemoryObjectStore): Unit =
    store.afterCreate =
      uri =>
        store.afterCreate = _ => ()
        val v2 = String(store.getObject(uri.toString).get)
        val id = """"current-snapshot-id":(\d+)""".r.findFirstMatchIn(v2).get.group(1)
        // The manifest list is named after its snapshot
        store
          .keys(s"${metaDir}snap-${id}")
          .foreach(k => store.putObject(k.replace(id, "77"), store.getObject(k).get))
        store.putObject(
          s"${metaDir}v3.metadata.json",
          """"metadata-log":\[[^\]]*\]"""
            .r
            .replaceFirstIn(v2.replace(id, "77"), "\"metadata-log\":[]")
            .getBytes
        )

  for (what, setup) <- Seq[(String, MemoryObjectStore => Unit)](
      "whose response was lost"       -> (_.loseCreateResponse = true),
      "that was refused when retried" -> (_.refuseRetriedCreate = true),
      "that succeeded"                -> (_ => ())
    )
  do
    test(s"a create ${what} keeps its files after its snapshot expired") {
      val store = MemoryObjectStore()
      Parquet
        .writeDatasetAsync(store, bucketRoot, sale(1), asIceberg)
        .flatMap { _ =>
          expireAfterCreate(store)
          setup(store)
          Parquet
            .writeDatasetAsync(store, bucketRoot, sale(9), append)
            .map(_ => fail("the commit should fail"))
            .recover { case e: ParquetException =>
              e.getMessage shouldContain "landed"
            }
        }
        .flatMap(_ => idsAsync(store))
        // Not twice, and its files aren't deleted
        .map(_ shouldBe Seq(1L, 9L))
    }

  test("a delete keeps its files when the table can't be listed after its commit") {
    val store = SyncMemoryStore()
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1) ++ sale(2), asIceberg)
      .flatMap { _ =>
        store.afterCreate = _ => store.down = true
        intercept[Exception](Iceberg.deleteRows(store, bucketRoot, ParquetFilter.col("id") === 2L))
        store.down shouldBe true
        store.down = false
        idsAsync(store)
      }
      .map(_ shouldBe Seq(1L))
  }

  // Runs commit steps on files in memory. `beforeCreate` runs once, before the first create
  private def run[A](
      files: scala.collection.mutable.Map[String, Array[Byte]],
      start: IcebergWrite.Step[A]
  )(beforeCreate: String => Unit): A =
    import IcebergWrite.Step
    var hook                   = beforeCreate
    def loop(step: Step[A]): A =
      step match
        case Step.Done(v) =>
          v
        case Step.ListDir(dir, next) =>
          loop(next(files.keys.filter(_.startsWith(dir)).map(_.substring(dir.length)).toSeq))
        case Step.Fetch(p, next) =>
          loop(next(files(p)))
        case Step.Put(p, bytes, next) =>
          files(p) = bytes
          loop(next())
        case Step.Create(p, bytes, next) =>
          val h = hook
          hook = _ => ()
          h(p)
          val absent = !files.contains(p)
          if absent then
            files(p) = bytes
          loop(next(absent))
        case Step.Delete(p, next) =>
          files.remove(p)
          loop(next())
        case other =>
          fail(s"Unexpected step: ${other}")
    loop(start)

  end run

  private val layout = IcebergWrite.Layout(s"${bucketRoot}/", objects = true, bucketRoot)

  // Commits appends, then gives the files, and those of a table where version 4 is the newest one
  // and version 3 was deleted
  private def staleAt3 =
    val store                         = MemoryObjectStore()
    def filesOf(s: MemoryObjectStore) = scala
      .collection
      .mutable
      .Map
      .from(s.keys(s"${bucketRoot}/").map(k => k -> s.getObject(k).get))
    Parquet
      .writeDatasetAsync(store, bucketRoot, sale(1), asIceberg)
      .flatMap(_ => Parquet.writeDatasetAsync(store, bucketRoot, sale(2), append))
      .flatMap { _ =>
        val before = filesOf(store)
        Parquet
          .writeDatasetAsync(store, bucketRoot, sale(3), append)
          .flatMap(_ => Parquet.writeDatasetAsync(store, bucketRoot, sale(4), append))
          .map { _ =>
            val after = filesOf(store)
            after.remove(s"${metaDir}v3.metadata.json")
            (before, after)
          }
      }

  test("a schema change that creates a deleted version again is applied to the newest one") {
    staleAt3.map { (files, others) =>
      val change = IcebergTableChange.SetProperty("owner", "etl")
      val done   = run(files, IcebergWrite.alter(layout, Seq(change)))(_ => files ++= others)
      done.version shouldBe 5
      String(files(s"${metaDir}v5.metadata.json")) shouldContain "etl"
    }
  }

  test("an expiry that creates a deleted version again expires the newest one") {
    staleAt3.map { (files, others) =>
      val done = run(files, IcebergWrite.expire(layout, 1))(_ => files ++= others).get
      // It returns the files to delete, so they must be those of version 4
      done.version shouldBe 5
      done.snapshots shouldBe 3
    }
  }

end IcebergStaleVersionTest

/** Also answers sync calls. While it is `down`, listings fail */
private class SyncMemoryStore extends MemoryObjectStore():
  var down = false

  private def infoOf(key: String): Option[ObjectInfo] = getObject(key).map(b =>
    ObjectInfo(ObjectUri.parse(key), b.length.toLong)
  )

  override def head(uri: ObjectUri): Option[ObjectInfo] = infoOf(uri.toString)
  override def get(uri: ObjectUri): Array[Byte]         = getObject(uri.toString).get
  override def getRange(uri: ObjectUri, offset: Long, length: Long): Array[Byte] = get(uri).slice(
    offset.toInt,
    (offset + length).toInt
  )

  override def put(uri: ObjectUri, content: Array[Byte], contentType: String): Unit = putObject(
    uri.toString,
    content
  )

  override def putIfAbsent(
      uri: ObjectUri,
      content: Array[Byte],
      contentType: String
  ): Option[String] =
    if getObject(uri.toString).isDefined then
      None
    else
      putObject(uri.toString, content)
      afterCreate(uri)
      Some("1")

  override def list(uri: ObjectUri, recursive: Boolean): Seq[ObjectInfo] =
    if down then
      throw java.io.IOException("the store is down")
    keys(uri.toString).flatMap(infoOf)

  override def delete(uri: ObjectUri): Unit = removeObject(uri.toString)

  override def newOutputStream(uri: ObjectUri, contentType: String): ObjectOutputStream =
    new ObjectOutputStream:
      private val out                                            = java.io.ByteArrayOutputStream()
      override def write(b: Int): Unit                           = out.write(b)
      override def write(b: Array[Byte], off: Int, n: Int): Unit = out.write(b, off, n)
      override def close(): Unit = putObject(uri.toString, out.toByteArray)
      override def abort(): Unit = ()

end SyncMemoryStore
