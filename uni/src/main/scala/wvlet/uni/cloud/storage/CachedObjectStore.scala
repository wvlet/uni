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
import wvlet.uni.rx.Rx

import scala.collection.mutable

/**
  * Settings of [[ObjectStore.cached]]
  *
  * @param maxBytes
  *   the most memory to use for cached objects. The least recently used ones are dropped first
  * @param maxEntryBytes
  *   the largest object or range to keep, so that one large read doesn't empty the cache
  * @param filter
  *   which objects to cache. Leave out objects that are replaced, such as a pointer to the current
  *   version
  */
case class ObjectCacheConfig(
    maxBytes: Long = ObjectCacheConfig.DefaultMaxBytes,
    maxEntryBytes: Option[Long] = None,
    filter: ObjectUri => Boolean = _ => true
):
  if maxBytes < 0 then
    throw IllegalArgumentException(s"maxBytes must not be negative: ${maxBytes}")

  def withMaxBytes(bytes: Long): ObjectCacheConfig      = copy(maxBytes = bytes)
  def withMaxEntryBytes(bytes: Long): ObjectCacheConfig = copy(maxEntryBytes = Some(bytes))
  def noMaxEntryBytes: ObjectCacheConfig                = copy(maxEntryBytes = None)
  def withFilter(filter: ObjectUri => Boolean): ObjectCacheConfig = copy(filter = filter)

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
  *   the memory they are counted as, including a fixed overhead for each
  */
case class ObjectCacheStats(hits: Long, misses: Long, evictions: Long, entries: Int, bytes: Long)

/**
  * An [[ObjectStore]] that keeps what it read in memory. Create it with [[ObjectStore.cached]].
  *
  * It is for objects that don't change once they are written. `get`, `getRange`, and `head` answer
  * from the cache; a missing object is never cached. `list`, `presign`, and every write go to the
  * underlying store. Writing or deleting an object through this store drops it from the cache, but
  * a change made elsewhere is not noticed: leave such objects out with
  * [[ObjectCacheConfig.withFilter]].
  *
  * Closing it closes the underlying store.
  */
final class CachedObjectStore private[storage] (
    private val store: ObjectStore,
    config: ObjectCacheConfig
) extends ObjectStore:
  import ObjectCache.Part

  private val cache = ObjectCache(config)

  def stats: ObjectCacheStats = cache.stats

  /** Drops everything that is cached */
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

  // A write that failed or was cancelled may still have landed, so the object is dropped either way
  private def writing[A](uri: ObjectUri)(write: => A): A =
    try write
    finally cache.invalidate(uri)

  private def writingAsync[A](uri: ObjectUri)(write: => Rx[A]): Rx[A] = write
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

  override def presign(uri: ObjectUri, method: HttpMethod, expiresSeconds: Long): String = store
    .presign(uri, method, expiresSeconds)

  override def close(): Unit =
    cache.clear()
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

  private val entries = java.util.LinkedHashMap[Key, Entry](16, 0.75f, /* accessOrder = */ true)

  // The cached parts of each object, to drop them together
  private val parts = mutable.HashMap.empty[ObjectUri, mutable.HashSet[Part]]

  // Counts the invalidations of the objects that share a slot. A read that started before one must
  // not put the bytes it brings back
  private val epochs = new Array[Int](1024)

  private var usedBytes = 0L
  private var hits      = 0L
  private var misses    = 0L
  private var evictions = 0L

  def stats: ObjectCacheStats = synchronized(
    ObjectCacheStats(hits, misses, evictions, entries.size(), usedBytes)
  )

  private def slot(uri: ObjectUri): Int = uri.hashCode & (epochs.length - 1)

  def epochOf(uri: ObjectUri): Int = synchronized(epochs(slot(uri)))

  private def count[A](found: Option[A]): Option[A] =
    if found.isDefined then
      hits += 1
    else
      misses += 1
    found

  def info(uri: ObjectUri): Option[ObjectInfo] = synchronized {
    count(
      entries.get(Key(uri, Part.Info)) match
        case Entry.Info(info) =>
          Some(info)
        case _ =>
          None
    )
  }

  private def stored(uri: ObjectUri, part: Part): Option[Array[Byte]] =
    entries.get(Key(uri, part)) match
      case Entry.Bytes(b) =>
        Some(b)
      case _ =>
        None

  /** A copy of the cached bytes, since callers may change what they read */
  def bytes(uri: ObjectUri, part: Part): Option[Array[Byte]] =
    val (found, whole) = synchronized {
      val whole = stored(uri, Part.Whole)
      (count(whole.orElse(stored(uri, part))), whole.isDefined)
    }
    found.map { b =>
      part match
        case Part.Range(offset, length) if whole =>
          val from = offset.min(b.length.toLong).toInt
          val to   = from + length.min((b.length - from).toLong).toInt
          java.util.Arrays.copyOfRange(b, from, to)
        case _ =>
          b.clone()
    }

  def putInfo(uri: ObjectUri, info: ObjectInfo, epoch: Int): Unit = put(
    Key(uri, Part.Info),
    Entry.Info(info),
    epoch
  )

  def putBytes(uri: ObjectUri, part: Part, bytes: Array[Byte], epoch: Int): Unit =
    if fits(bytes.length) then
      put(Key(uri, part), Entry.Bytes(bytes.clone()), epoch)

  private def fits(size: Long): Boolean =
    size + EntryOverhead <= config.maxBytes && config.maxEntryBytes.forall(size <= _)

  private def put(key: Key, entry: Entry, epoch: Int): Unit = synchronized {
    if epochs(slot(key.uri)) == epoch then
      remove(key)
      entries.put(key, entry)
      parts.getOrElseUpdate(key.uri, mutable.HashSet.empty) += key.part
      usedBytes += entry.size
      while usedBytes > config.maxBytes do
        remove(entries.keySet().iterator().next())
        evictions += 1
  }

  private def remove(key: Key): Unit =
    val old = entries.remove(key)
    if old != null then
      usedBytes -= old.size
      parts
        .get(key.uri)
        .foreach { ps =>
          ps -= key.part
          if ps.isEmpty then
            parts -= key.uri
        }

  def invalidate(uri: ObjectUri): Unit = synchronized {
    epochs(slot(uri)) += 1
    parts.get(uri).foreach(_.toSeq.foreach(p => remove(Key(uri, p))))
  }

  def clear(): Unit = synchronized {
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

  case class Key(uri: ObjectUri, part: Part)

  enum Entry:
    case Info(info: ObjectInfo)
    case Bytes(bytes: Array[Byte])

    def size: Long =
      this match
        case Info(_) =>
          EntryOverhead
        case Bytes(b) =>
          EntryOverhead + b.length
