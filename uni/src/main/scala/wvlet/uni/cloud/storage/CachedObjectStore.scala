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
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx

import scala.collection.mutable

/**
  * Settings of [[ObjectStore.cached]]
  *
  * @param maxBytes
  *   the most memory, or disk space with a directory, to use for cached objects. The least recently
  *   used ones are dropped first
  * @param maxEntryBytes
  *   the largest object or range to keep, so that one large read doesn't empty the cache
  * @param filter
  *   which objects to cache. Leave out objects that are replaced, such as a pointer to the current
  *   version
  * @param directory
  *   a local directory to keep the objects in instead of memory. Give each cache, and so each store
  *   and process, a directory of its own
  */
case class ObjectCacheConfig(
    maxBytes: Long = ObjectCacheConfig.DefaultMaxBytes,
    maxEntryBytes: Option[Long] = None,
    filter: ObjectUri => Boolean = _ => true,
    directory: Option[IOPath] = None
):
  if maxBytes < 0 then
    throw IllegalArgumentException(s"maxBytes must not be negative: ${maxBytes}")

  def withMaxBytes(bytes: Long): ObjectCacheConfig      = copy(maxBytes = bytes)
  def withMaxEntryBytes(bytes: Long): ObjectCacheConfig = copy(maxEntryBytes = Some(bytes))
  def noMaxEntryBytes: ObjectCacheConfig                = copy(maxEntryBytes = None)
  def withFilter(filter: ObjectUri => Boolean): ObjectCacheConfig = copy(filter = filter)

  def withDirectory(path: IOPath): ObjectCacheConfig = copy(directory = Some(path))
  def withDirectory(path: String): ObjectCacheConfig = withDirectory(IOPath.parse(path))
  def noDirectory: ObjectCacheConfig                 = copy(directory = None)

object ObjectCacheConfig:
  val DefaultMaxBytes: Long = 256L * 1024 * 1024

  def default: ObjectCacheConfig = ObjectCacheConfig()

/**
  * What an object cache did since it was created, and what it holds now
  *
  * @param hits
  *   reads answered without a request
  * @param misses
  *   reads of cacheable objects that went to the store
  * @param evictions
  *   entries dropped to stay within the limit
  * @param entries
  *   the objects, ranges, and object infos held now
  * @param bytes
  *   the memory or disk space they are counted as, including a fixed overhead for each
  */
case class ObjectCacheStats(hits: Long, misses: Long, evictions: Long, entries: Int, bytes: Long)

/**
  * An [[ObjectStore]] that keeps what it read, in memory or in a local directory. Create it with
  * [[ObjectStore.cached]].
  *
  * It is for objects that don't change once they are written. `get`, `getRange`, and `head` answer
  * from the cache; a missing object is never cached. `list`, `presign`, and every write go to the
  * underlying store. Writing or deleting an object through this store drops it from the cache, but
  * a change made elsewhere is not noticed: leave such objects out with
  * [[ObjectCacheConfig.withFilter]].
  *
  * With a directory, a cache opened on it later starts with the objects that are there, and an
  * object that can't be written to or read from the directory is read from the underlying store.
  * This needs a file system, so it doesn't work in browsers. Object info stays in memory.
  *
  * Closing it closes the underlying store. The files in a directory stay.
  */
final class CachedObjectStore private[storage] (
    private val store: ObjectStore,
    config: ObjectCacheConfig
) extends ObjectStore:
  import ObjectCache.Part

  private val cache = ObjectCache(config)

  def stats: ObjectCacheStats = cache.stats

  /** Drops everything that is cached, and deletes its files */
  def clear(): Unit = cache.clear()

  override def head(uri: ObjectUri): Option[ObjectInfo] =
    if !config.filter(uri) then
      store.head(uri)
    else
      cache.info(uri) match
        case None =>
          val epoch = cache.epochOf(uri)
          val info  = store.head(uri)
          info.foreach(cache.putInfo(uri, _, epoch))
          info
        case found =>
          found

  override def get(uri: ObjectUri): Array[Byte] = read(uri, Part.Whole)(store.get(uri))

  override def getRange(uri: ObjectUri, offset: Long, length: Long): Array[Byte] =
    if offset < 0 || length <= 0 then
      store.getRange(uri, offset, length)
    else
      read(uri, Part.Range(offset, length))(store.getRange(uri, offset, length))

  private def read(uri: ObjectUri, part: Part)(load: => Array[Byte]): Array[Byte] =
    if !config.filter(uri) then
      load
    else
      cache.bytes(uri, part) match
        case Some(bytes) =>
          bytes
        case None =>
          val epoch = cache.epochOf(uri)
          val bytes = load
          cache.putBytes(uri, part, bytes, epoch)
          bytes

  override def headAsync(uri: ObjectUri): Rx[Option[ObjectInfo]] = Rx
    .single(config.filter(uri))
    .flatMap { cacheable =>
      if !cacheable then
        store.headAsync(uri)
      else
        cache.info(uri) match
          case None =>
            val epoch = cache.epochOf(uri)
            store
              .headAsync(uri)
              .map { info =>
                info.foreach(cache.putInfo(uri, _, epoch))
                info
              }
          case found =>
            Rx.single(found)
    }

  override def getAsync(uri: ObjectUri): Rx[Array[Byte]] =
    readAsync(uri, Part.Whole)(store.getAsync(uri))

  override def getRangeAsync(uri: ObjectUri, offset: Long, length: Long): Rx[Array[Byte]] =
    if offset < 0 || length <= 0 then
      store.getRangeAsync(uri, offset, length)
    else
      readAsync(uri, Part.Range(offset, length))(store.getRangeAsync(uri, offset, length))

  private def readAsync(uri: ObjectUri, part: Part)(load: => Rx[Array[Byte]]): Rx[Array[Byte]] = Rx
    .single(config.filter(uri))
    .flatMap { cacheable =>
      if !cacheable then
        load
      else
        cache.bytes(uri, part) match
          case Some(bytes) =>
            Rx.single(bytes)
          case None =>
            val epoch = cache.epochOf(uri)
            load.map { bytes =>
              cache.putBytes(uri, part, bytes, epoch)
              bytes
            }
    }

  // Drops the object before the write, so that a crash can't leave its old file in a directory, and
  // again after it, for the reads in between. A write that failed or was cancelled may have landed
  private def writing[A](uri: ObjectUri)(write: => A): A =
    cache.invalidate(uri)
    try write
    finally cache.invalidate(uri)

  private def writingAsync[A](uri: ObjectUri)(write: => Rx[A]): Rx[A] = Rx
    .single(cache.invalidate(uri))
    .flatMap(_ => write)
    .tapOn { case _ =>
      cache.invalidate(uri)
    }
    .onCancel(cache.invalidate(uri))

  override def put(uri: ObjectUri, content: Array[Byte], contentType: String): Unit =
    writing(uri)(store.put(uri, content, contentType))

  override def putIfAbsent(
      uri: ObjectUri,
      content: Array[Byte],
      contentType: String
  ): Option[String] = writing(uri)(store.putIfAbsent(uri, content, contentType))

  override def putIfMatch(
      uri: ObjectUri,
      content: Array[Byte],
      version: String,
      contentType: String
  ): Option[String] = writing(uri)(store.putIfMatch(uri, content, version, contentType))

  override def delete(uri: ObjectUri): Unit = writing(uri)(store.delete(uri))

  override def putAsync(uri: ObjectUri, content: Array[Byte], contentType: String): Rx[Unit] =
    writingAsync(uri)(store.putAsync(uri, content, contentType))

  override def putIfAbsentAsync(
      uri: ObjectUri,
      content: Array[Byte],
      contentType: String
  ): Rx[Option[String]] = writingAsync(uri)(store.putIfAbsentAsync(uri, content, contentType))

  override def putIfMatchAsync(
      uri: ObjectUri,
      content: Array[Byte],
      version: String,
      contentType: String
  ): Rx[Option[String]] =
    writingAsync(uri)(store.putIfMatchAsync(uri, content, version, contentType))

  override def deleteAsync(uri: ObjectUri): Rx[Unit] = writingAsync(uri)(store.deleteAsync(uri))

  override def newOutputStream(uri: ObjectUri, contentType: String): ObjectOutputStream =
    val out = store.newOutputStream(uri, contentType)
    new ObjectOutputStream:
      override def write(b: Int): Unit                             = out.write(b)
      override def write(b: Array[Byte], off: Int, len: Int): Unit = out.write(b, off, len)
      override def flush(): Unit                                   = out.flush()
      override def close(): Unit                                   = writing(uri)(out.close())
      override def abort(): Unit                                   = out.abort()

  override def list(uri: ObjectUri, recursive: Boolean): Seq[ObjectInfo] = store.list(
    uri,
    recursive
  )

  override def listAsync(uri: ObjectUri, recursive: Boolean): Rx[Seq[ObjectInfo]] = store.listAsync(
    uri,
    recursive
  )

  override private[cloud] def listUntil(uri: ObjectUri, recursive: Boolean)(
      found: ObjectInfo => Boolean
  ): Seq[ObjectInfo] = store.listUntil(uri, recursive)(found)

  override private[cloud] def listUntilAsync(uri: ObjectUri, recursive: Boolean)(
      found: ObjectInfo => Boolean
  ): Rx[Seq[ObjectInfo]] = store.listUntilAsync(uri, recursive)(found)

  override def presign(uri: ObjectUri, method: HttpMethod, expiresSeconds: Long): String = store
    .presign(uri, method, expiresSeconds)

  override def close(): Unit =
    cache.close()
    store.close()

end CachedObjectStore

private[cloud] object CachedObjectStore:
  /**
    * The store that answers the requests of `store`, under any number of caches. Code that checks
    * the settings of a store must look here
    */
  def originOf(store: ObjectStore): ObjectStore =
    store match
      case c: CachedObjectStore =>
        originOf(c.store)
      case s =>
        s

/** The entries of a [[CachedObjectStore]], in least recently used order */
private[storage] final class ObjectCache(config: ObjectCacheConfig):
  import ObjectCache.*

  private val directory = config.directory.map(ObjectCacheDirectory(_))
  private val entries   = java.util.LinkedHashMap[Key, Entry](16, 0.75f, /* accessOrder = */ true)

  // The cached parts of each object, to drop them together
  private val parts = mutable.HashMap.empty[String, mutable.HashSet[Part]]

  // Counts the invalidations of the objects that share a slot. A read that started before one must
  // not put the bytes it brings back
  private val epochs = new Array[Int](1024)

  private var usedBytes = 0L
  private var hits      = 0L
  private var misses    = 0L
  private var evictions = 0L

  directory.foreach { dir =>
    dir
      .open()
      .foreach { (id, part, size) =>
        if fits(size) then
          add(Key(id, part), Entry.File(size))
        else
          dir.delete(id, part, size)
      }
  }

  def stats: ObjectCacheStats = synchronized(
    ObjectCacheStats(hits, misses, evictions, entries.size(), usedBytes)
  )

  private def idOf(uri: ObjectUri): String =
    if directory.isDefined then
      ObjectCacheDirectory.idOf(uri)
    else
      uri.toString

  private def slot(id: String): Int = id.hashCode & (epochs.length - 1)

  def epochOf(uri: ObjectUri): Int =
    val id = idOf(uri)
    synchronized(epochs(slot(id)))

  private def count[A](found: Option[A]): Option[A] = synchronized {
    if found.isDefined then
      hits += 1
    else
      misses += 1
    found
  }

  def info(uri: ObjectUri): Option[ObjectInfo] =
    val key   = Key(idOf(uri), Part.Info)
    val found =
      synchronized(entries.get(key)) match
        case Entry.Info(info) =>
          Some(info)
        case _ =>
          None
    count(found)

  /** A copy of the cached bytes, since callers may change what they read */
  def bytes(uri: ObjectUri, part: Part): Option[Array[Byte]] =
    val id           = idOf(uri)
    val whole        = Key(id, Part.Whole)
    val (key, entry) = synchronized {
      entries.get(whole) match
        case null =>
          (Key(id, part), entries.get(Key(id, part)))
        case e =>
          (whole, e)
    }
    count(
      if entry == null then
        None
      else
        val size             = entry.length
        val (offset, length) =
          part match
            case Part.Range(offset, length) if key.part == Part.Whole =>
              val from = offset.min(size)
              (from, length.min(size - from).toInt)
            case _ =>
              (0L, size.toInt)
        entry match
          case Entry.Bytes(b) =>
            Some(java.util.Arrays.copyOfRange(b, offset.toInt, offset.toInt + length))
          case _ =>
            val bytes = directory.flatMap(_.read(id, key.part, size, offset, length))
            if bytes.isEmpty then
              synchronized {
                // Unless another read has already replaced the file
                if entries.get(key) eq entry then
                  remove(key)
              }
            bytes
    )

  end bytes

  def putInfo(uri: ObjectUri, info: ObjectInfo, epoch: Int): Unit =
    val id = idOf(uri)
    synchronized {
      if epochs(slot(id)) == epoch then
        add(Key(id, Part.Info), Entry.Info(info))
    }

  def putBytes(uri: ObjectUri, part: Part, bytes: Array[Byte], epoch: Int): Unit =
    if fits(bytes.length) then
      val id  = idOf(uri)
      val key = Key(id, part)
      directory match
        case None =>
          val copy = bytes.clone()
          synchronized {
            if epochs(slot(id)) == epoch then
              add(key, Entry.Bytes(copy))
          }
        case Some(dir) =>
          dir
            .write(id, bytes)
            .foreach { file =>
              synchronized {
                if epochs(slot(id)) != epoch then
                  dir.discard(file)
                else if dir.publish(file, id, part, bytes.length) then
                  add(key, Entry.File(bytes.length))
              }
            }

  private def fits(size: Long): Boolean =
    size + EntryOverhead <= config.maxBytes && config.maxEntryBytes.forall(size <= _)

  private def add(key: Key, entry: Entry): Unit =
    // A file of the same size has already been replaced
    if entries.get(key) != entry then
      remove(key)
    val old = entries.put(key, entry)
    if old != null then
      usedBytes -= old.size
    parts.getOrElseUpdate(key.id, mutable.HashSet.empty) += key.part
    usedBytes += entry.size
    while usedBytes > config.maxBytes do
      remove(entries.keySet().iterator().next())
      evictions += 1

  private def remove(key: Key): Unit =
    val old = entries.remove(key)
    if old != null then
      usedBytes -= old.size
      old match
        case Entry.File(size) =>
          directory.foreach(_.delete(key.id, key.part, size))
        case _ =>
      parts
        .get(key.id)
        .foreach { ps =>
          ps -= key.part
          if ps.isEmpty then
            parts -= key.id
        }

  def invalidate(uri: ObjectUri): Unit =
    val id = idOf(uri)
    synchronized {
      epochs(slot(id)) += 1
      parts.get(id).foreach(_.toSeq.foreach(p => remove(Key(id, p))))
    }

  def clear(): Unit = synchronized {
    entries.keySet().toArray(Array.empty[Key]).foreach(remove)
    close()
  }

  /** Forgets the entries, but leaves their files for a later cache */
  def close(): Unit = synchronized {
    epochs.indices.foreach(epochs(_) += 1)
    entries.clear()
    parts.clear()
    usedBytes = 0
  }

end ObjectCache

private[storage] object ObjectCache:
  /** Roughly what the keys and maps take for one entry */
  val EntryOverhead: Long = 256

  enum Part:
    case Info
    case Whole
    case Range(offset: Long, length: Long)

  /** A part of the object that `id` stands for: its URI, or the hash of that in a directory */
  case class Key(id: String, part: Part)

  enum Entry:
    case Info(info: ObjectInfo)
    case Bytes(bytes: Array[Byte])
    case File(fileSize: Long)

    /** The number of bytes of the object */
    def length: Long =
      this match
        case Info(_) =>
          0
        case Bytes(b) =>
          b.length
        case File(n) =>
          n

    def size: Long = EntryOverhead + length
