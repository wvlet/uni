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
package wvlet.uni.cloud.storage

import wvlet.uni.http.HttpMethod
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.UniTest

import scala.collection.mutable

/** Objects in memory, with a log of the reads that reached the store */
private class ReadLogStore extends ObjectStore:
  private val objects = mutable.TreeMap.empty[String, Array[Byte]]
  private var version = 0
  val reads           = mutable.ArrayBuffer.empty[String]
  var closed: Boolean = false

  /** Runs once, after the next read took its bytes and before it returns them */
  var duringRead: () => Unit = () => ()

  private def finishRead[A](result: A): A =
    val hook = duringRead
    duringRead = () => ()
    hook()
    result

  /** Another process replaces the object */
  def replace(uri: ObjectUri, content: Array[Byte]): Unit =
    version += 1
    objects(uri.toString) = content.clone()

  private def bytesOf(uri: ObjectUri): Array[Byte] = objects.getOrElse(
    uri.toString,
    throw StorageException(StorageErrorCode.NoSuchKey, s"Missing: ${uri}", Some(404))
  )

  override def head(uri: ObjectUri): Option[ObjectInfo] =
    reads += s"head ${uri.key}"
    finishRead(objects.get(uri.toString).map(b => ObjectInfo(uri, b.length.toLong)))

  override def get(uri: ObjectUri): Array[Byte] =
    reads += s"get ${uri.key}"
    finishRead(bytesOf(uri).clone())

  override def getRange(uri: ObjectUri, offset: Long, length: Long): Array[Byte] =
    StorageSupport.checkRange(offset, length)
    reads += s"range ${uri.key} ${offset}+${length}"
    finishRead(bytesOf(uri).slice(offset.toInt, (offset + length).min(Int.MaxValue).toInt))

  var beforePut: () => Unit = () => ()

  override def put(uri: ObjectUri, content: Array[Byte], contentType: String): Unit =
    beforePut()
    replace(uri, content)

  override def putIfAbsent(uri: ObjectUri, content: Array[Byte], contentType: String) =
    Option.when(!objects.contains(uri.toString)) {
      replace(uri, content)
      version.toString
    }

  override def putIfMatch(
      uri: ObjectUri,
      content: Array[Byte],
      expected: String,
      contentType: String
  ) =
    replace(uri, content)
    Some(version.toString)

  override def list(uri: ObjectUri, recursive: Boolean): Seq[ObjectInfo] =
    reads += s"list ${uri.key}"
    Seq.empty

  override def delete(uri: ObjectUri): Unit = objects -= uri.toString

  override def newOutputStream(uri: ObjectUri, contentType: String): ObjectOutputStream =
    val buf = java.io.ByteArrayOutputStream()
    new ObjectOutputStream:
      def write(b: Int): Unit    = buf.write(b)
      def abort(): Unit          = ()
      override def close(): Unit = replace(uri, buf.toByteArray)

  override def presign(uri: ObjectUri, method: HttpMethod, expiresSeconds: Long) = uri.toString

  override def headAsync(uri: ObjectUri) = Rx.single(head(uri))
  override def getAsync(uri: ObjectUri)  = Rx.single(get(uri))

  override def getRangeAsync(uri: ObjectUri, offset: Long, length: Long) = Rx.single(
    getRange(uri, offset, length)
  )

  var putNeverAnswers = false

  override def putAsync(uri: ObjectUri, content: Array[Byte], contentType: String): Rx[Unit] =
    if putNeverAnswers then
      put(uri, content, contentType)
      Rx.queue[Unit]()
    else
      Rx.single(put(uri, content, contentType))

  override def putIfAbsentAsync(uri: ObjectUri, content: Array[Byte], contentType: String) = Rx
    .single(putIfAbsent(uri, content, contentType))

  override def putIfMatchAsync(
      uri: ObjectUri,
      content: Array[Byte],
      expected: String,
      contentType: String
  ) = Rx.single(putIfMatch(uri, content, expected, contentType))

  override def listAsync(uri: ObjectUri, recursive: Boolean) = Rx.single(list(uri, recursive))
  override def deleteAsync(uri: ObjectUri)                   = Rx.single(delete(uri))
  override def close(): Unit                                 = closed = true

end ReadLogStore

class CachedObjectStoreTest extends UniTest:
  private val a = ObjectUri("bucket", "a")
  private val b = ObjectUri("bucket", "b")
  private val c = ObjectUri("bucket", "c")

  private def bytes(size: Int, seed: Int = 0): Array[Byte] =
    Array.tabulate(size)(i => (i + seed).toByte)

  private def newStore(config: ObjectCacheConfig = ObjectCacheConfig()) =
    val origin = ReadLogStore()
    origin.replace(a, bytes(100))
    origin.replace(b, bytes(100, 1))
    origin.replace(c, bytes(100, 2))
    (origin, ObjectStore.cached(origin, config))

  // Room for `n` objects of 100 bytes
  private def roomFor(n: Int): Long = n * (100 + ObjectCache.EntryOverhead)

  test("read an object, a range, and its info once") {
    val (origin, store) = newStore()
    for _ <- 1 to 2 do
      store.getRange(a, 10, 5).toSeq shouldBe bytes(100).slice(10, 15).toSeq
      store.get(b).toSeq shouldBe bytes(100, 1).toSeq
      store.head(a).map(_.size) shouldBe Some(100L)
    origin.reads.toSeq shouldBe Seq("range a 10+5", "get b", "head a")
    store.stats shouldBe
      ObjectCacheStats(
        hits = 3,
        misses = 3,
        evictions = 0,
        entries = 3,
        bytes = 105 + 3 * ObjectCache.EntryOverhead
      )
  }

  test("read ranges out of a cached whole object") {
    val (origin, store) = newStore()
    store.get(a)
    store.getRange(a, 0, 100).toSeq shouldBe bytes(100).toSeq
    store.getRange(a, 90, 50).toSeq shouldBe bytes(100).drop(90).toSeq
    store.getRange(a, 90, Long.MaxValue).toSeq shouldBe bytes(100).drop(90).toSeq
    store.getRange(a, 100, 5).toSeq shouldBe Seq.empty
    store.getRange(a, Long.MaxValue, 5).toSeq shouldBe Seq.empty
    origin.reads.toSeq shouldBe Seq("get a")
  }

  test("share the cache between sync and async reads") {
    val (origin, store) = newStore()
    val reads           =
      for
        x <- store.getAsync(a)
        y <- store.getAsync(a)
        r <- store.getRangeAsync(b, 1, 2)
        s <- store.getRangeAsync(b, 1, 2)
        h <- store.headAsync(c)
        i <- store.headAsync(c)
      yield (x.toSeq == y.toSeq, r.toSeq == s.toSeq, h.isDefined && h == i)
    reads.map { same =>
      same shouldBe (true, true, true)
      store.get(a).toSeq shouldBe bytes(100).toSeq
      origin.reads.toSeq shouldBe Seq("get a", "range b 1+2", "head c")
    }
  }

  test("give each caller its own bytes") {
    val (_, store) = newStore()
    for _ <- 1 to 3 do
      val x = store.get(a)
      x.toSeq shouldBe bytes(100).toSeq
      x(0) = 42
  }

  test("drop the least recently used entries to stay within the limit") {
    val (origin, store) = newStore(ObjectCacheConfig().withMaxBytes(roomFor(2)))
    store.get(a)
    store.get(b)
    store.get(a)
    store.get(c) // drops b
    store.get(a)
    store.stats.evictions shouldBe 1L
    store.stats.bytes shouldBe roomFor(2)
    store.get(b)
    origin.reads.toSeq shouldBe Seq("get a", "get b", "get c", "get b")
  }

  test("pass through reads that are too large to keep") {
    val large = ObjectCacheConfig().withMaxEntryBytes(99)
    val small = ObjectCacheConfig().withMaxBytes(roomFor(1) - 1)
    val none  = ObjectCacheConfig().withMaxBytes(0)
    for config <- Seq(large, small, none) do
      val (origin, store) = newStore(config)
      store.get(a)
      store.get(a)
      store.head(a)
      origin.reads.size shouldBe 3
      (store.stats.bytes <= config.maxBytes) shouldBe true
      store.stats.entries shouldBe store.stats.bytes / ObjectCache.EntryOverhead
    intercept[IllegalArgumentException] {
      ObjectCacheConfig().withMaxBytes(-1)
    }
  }

  test("leave out what the filter rejects") {
    val (origin, store) = newStore(ObjectCacheConfig().withFilter(_ != a))
    store.get(a)
    origin.replace(a, bytes(3))
    store.get(a).length shouldBe 3
    store.getRange(a, 0, 1)
    store.head(a).map(_.size) shouldBe Some(3L)
    store
      .getAsync(a)
      .map { x =>
        x.length shouldBe 3
        store.stats shouldBe ObjectCacheStats(0, 0, 0, 0, 0)
      }
  }

  test("don't cache a missing object") {
    val (origin, store) = newStore()
    val d               = ObjectUri("bucket", "d")
    store.head(d) shouldBe None
    intercept[StorageException] {
      store.get(d)
    }.isNotFound shouldBe true
    origin.replace(d, bytes(2))
    store.head(d).map(_.size) shouldBe Some(2L)
    store.get(d).length shouldBe 2
  }

  test("drop an object that is written through the store") {
    val writes = Seq[(String, ObjectStore => Any)](
      "put"         -> (_.put(a, bytes(1))),
      "putIfMatch"  -> (_.putIfMatch(a, bytes(1), "1")),
      "putIfAbsent" -> { s =>
        s.delete(a)
        s.putIfAbsent(a, bytes(1))
      },
      "newOutputStream" -> { s =>
        val out = s.newOutputStream(a)
        out.write(bytes(1))
        out.close()
      }
    )
    for (name, write) <- writes do
      val (_, store) = newStore()
      store.get(a)
      store.getRange(a, 0, 50)
      store.head(a)
      store.get(b)
      write(store)
      (
        name,
        store.get(a).length,
        store.getRange(a, 0, 50).length,
        store.head(a).map(_.size)
      ) shouldBe (name, 1, 1, Some(1L))
  }

  test("drop an object that is written or deleted asynchronously") {
    val (origin, store) = newStore()
    store.get(a)
    store.get(b)
    for
      _ <- store.putAsync(a, bytes(1))
      x <- store.getAsync(a)
      _ <- store.deleteAsync(b)
      h <- store.headAsync(b)
    yield
      x.length shouldBe 1
      h shouldBe None
  }

  test("drop an object whose asynchronous write is cancelled") {
    val (origin, store) = newStore()
    store.get(a)
    origin.putNeverAnswers = true
    store.putAsync(a, bytes(1)).run(_ => ()).cancel
    store.get(a).length shouldBe 1
  }

  test("don't keep bytes that a write replaced while they were read") {
    val (origin, store) = newStore()
    origin.duringRead = () => store.put(a, bytes(1))
    store.get(a).length shouldBe 100
    store.get(a).length shouldBe 1
    origin.duringRead = () => store.clear()
    store.get(b)
    store.get(b)
    origin.reads.count(_ == "get b") shouldBe 2
  }

  test("send other calls to the underlying store") {
    val (origin, store) = newStore()
    store.list(a, recursive = true)
    store.list(a, recursive = true)
    store.presign(a) shouldBe a.toString
    intercept[IllegalArgumentException] {
      store.getRange(a, -1, 5)
    }
    origin.reads.toSeq shouldBe Seq("list a", "list a")
    store.get(a)
    store.close()
    origin.closed shouldBe true
    store.stats.entries shouldBe 0
  }

  private def withDirectory(body: (IOPath, ObjectCacheConfig) => Unit): Unit =
    if FileSystem.isBrowser then
      skip("needs a file system")
    val parent = FileSystem.createTempDirectory("object-cache")
    try
      val dir = parent / "cache"
      body(dir, ObjectCacheConfig().withDirectory(dir))
    finally
      FileSystem.deleteRecursively(parent)

  private def filesIn(dir: IOPath): Seq[String] = FileSystem.listInfo(dir).map(_.path.fileName)

  test("keep objects in a directory, and find them again after a restart") {
    withDirectory { (dir, config) =>
      val (origin, store) = newStore(config)
      for _ <- 1 to 2 do
        store.get(a).toSeq shouldBe bytes(100).toSeq
        store.getRange(a, 90, 50).toSeq shouldBe bytes(100).drop(90).toSeq
        store.getRange(a, 200, 5).toSeq shouldBe Seq.empty
        store.getRange(b, 10, 5).toSeq shouldBe bytes(100, 1).slice(10, 15).toSeq
      origin.reads.toSeq shouldBe Seq("get a", "range b 10+5")
      store.stats.bytes shouldBe 105 + 2 * ObjectCache.EntryOverhead
      store.close()
      filesIn(dir).size shouldBe 2

      val (origin2, reopened) = newStore(config)
      reopened.stats.bytes shouldBe 105 + 2 * ObjectCache.EntryOverhead
      reopened.get(a).toSeq shouldBe bytes(100).toSeq
      reopened.getRange(b, 10, 5).toSeq shouldBe bytes(100, 1).slice(10, 15).toSeq
      origin2.reads.toSeq shouldBe Seq.empty
      reopened.clear()
      filesIn(dir) shouldBe Seq.empty
    }
  }

  test("keep an empty object in a directory") {
    withDirectory { (_, config) =>
      val (origin, store) = newStore(config)
      origin.replace(a, bytes(0))
      store.get(a).length shouldBe 0
      store.get(a).length shouldBe 0
      origin.reads.size shouldBe 1
    }
  }

  test("delete the files of dropped objects") {
    withDirectory { (dir, config) =>
      val (origin, store) = newStore(config.withMaxBytes(roomFor(2)))
      store.get(a)
      store.get(b)
      store.get(a)
      store.get(c) // drops b
      filesIn(dir).size shouldBe 2
      store.get(a)
      origin.reads.size shouldBe 3
      store.put(a, bytes(1))
      filesIn(dir).size shouldBe 1
      store.get(a).length shouldBe 1
      origin.duringRead = () => store.put(b, bytes(1))
      store.get(b).length shouldBe 100
      store.get(b).length shouldBe 1

      // A replaced object of another size leaves no file behind
      store.clear()
      store.get(a)
      store.getRange(a, 0, 1)
      filesIn(dir).size shouldBe 1

      // Smaller limits apply to the files that are already there
      store.clear()
      Seq(c, b).foreach(store.get(_))
      origin.replace(a, bytes(1000))
      store.get(a)
      store.close()
      val (_, noLarge) = newStore(config.withMaxEntryBytes(500))
      (filesIn(dir).size, noLarge.stats.evictions) shouldBe (noLarge.stats.entries, 0L)
      noLarge.close()
      val (_, smaller) = newStore(config.withMaxBytes(roomFor(1)))
      (smaller.stats.bytes <= roomFor(1)) shouldBe true
      filesIn(dir).size shouldBe smaller.stats.entries
    }
  }

  test("leave files it didn't write alone, and delete its own unfinished ones") {
    withDirectory { (dir, config) =>
      val id     = ObjectCacheDirectory.idOf(a)
      val temp   = s"${id}.00000000-0000-4000-8000-000000000000.tmp"
      val others = Seq("notes.txt", s"${id}.txt", "1.object")
      FileSystem.createDirectory(dir)
      (temp +: others).foreach(name => FileSystem.writeString(dir / name, "x"))
      val (_, store) = newStore(config)
      store.stats.entries shouldBe 0
      store.get(a)
      store.clear()
      filesIn(dir).sorted shouldBe others.sorted
    }
  }

  test("read from the store when a file is gone, cut short, or can't be written") {
    withDirectory { (dir, config) =>
      val (origin, store) = newStore(config)
      store.get(a)
      val file = dir / filesIn(dir).head
      FileSystem.delete(file)
      store.get(a).toSeq shouldBe bytes(100).toSeq
      FileSystem.writeBytes(file, bytes(10))
      store.get(a).toSeq shouldBe bytes(100).toSeq
      store.get(a).toSeq shouldBe bytes(100).toSeq
      origin.reads.size shouldBe 3

      // Cut short while no cache is open
      store.close()
      FileSystem.writeBytes(file, bytes(10))
      val (_, reopened) = newStore(config)
      filesIn(dir) shouldBe Seq.empty
      reopened.get(a).toSeq shouldBe bytes(100).toSeq

      FileSystem.deleteRecursively(dir)
      FileSystem.writeString(dir, "a file where the directory was")
      store.get(b).toSeq shouldBe bytes(100, 1).toSeq
      store.get(b).toSeq shouldBe bytes(100, 1).toSeq
      origin.reads.count(_ == "get b") shouldBe 2
    }
  }

  test("put a cache in memory in front of one in a directory") {
    withDirectory { (_, config) =>
      val (origin, onDisk) = newStore(config)
      val store = ObjectStore.cached(onDisk, ObjectCacheConfig().withMaxBytes(roomFor(1)))
      store.get(a)
      store.get(b) // drops a from memory, not from the directory
      store.get(a)
      store.get(a)
      origin.reads.toSeq shouldBe Seq("get a", "get b")
      onDisk.stats.hits shouldBe 1L
      store.stats.hits shouldBe 1L
      store.put(a, bytes(1))
      store.get(a).length shouldBe 1
    }
  }

  test("drop the file of an object before it is written") {
    withDirectory { (dir, config) =>
      val (origin, store) = newStore(config)
      store.get(a)
      origin.beforePut = () => filesIn(dir) shouldBe Seq.empty
      store.put(a, bytes(1))
      origin.beforePut = () => ()
      store.get(a).length shouldBe 1
    }
  }

  test("make the cache directory readable by its owner only") {
    withDirectory { (dir, config) =>
      def permissions: Option[String] =
        try
          Some(FileSystem.permissions(dir).toPermString)
        catch
          case _: UnsupportedOperationException =>
            None
      val (_, store) = newStore(config)
      permissions.foreach(_ shouldBe "rwx------")
      // Also when it was removed, such as by a cleaner of temporary files
      FileSystem.deleteRecursively(dir)
      store.get(a)
      filesIn(dir).size shouldBe 1
      permissions.foreach(_ shouldBe "rwx------")
    }
  }

end CachedObjectStoreTest
