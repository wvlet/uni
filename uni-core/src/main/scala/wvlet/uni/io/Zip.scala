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

/**
  * Metadata for a single entry in a zip archive.
  *
  * @param name
  *   The entry name (path within the archive, using forward slashes)
  * @param size
  *   The uncompressed size in bytes
  * @param compressedSize
  *   The compressed size in bytes
  * @param isDirectory
  *   Whether this entry represents a directory
  * @param lastModified
  *   The last modification time in epoch milliseconds
  */
case class ZipEntry(
    name: String,
    size: Long,
    compressedSize: Long,
    isDirectory: Boolean,
    lastModified: Long
)

/**
  * Cross-platform zip archive utilities.
  *
  * Platform implementations:
  *   - JVM: Uses java.util.zip (ZipOutputStream, ZipInputStream, ZipFile)
  *   - Scala.js (Node.js): Uses Node's zlib module with manual ZIP format handling
  *   - Scala Native: Uses java.util.zip (requires linking to zlib)
  */
object Zip extends ZipCompat

/**
  * Base trait for zip operations. Platform-specific implementations extend this trait.
  */
trait ZipApi:
  /**
    * Creates a zip archive from the given source files and directories.
    *
    * If a source is a directory, all files within it are added recursively. Entry names use forward
    * slashes and are relative to each source's parent directory.
    *
    * @param target
    *   The target zip file path
    * @param sources
    *   The source files and directories to include. The target and links to it are skipped inside a
    *   directory
    * @throws IOOperationException
    *   if one of the sources is the target, also through a link. The file is kept
    */
  def create(target: IOPath, sources: Seq[IOPath]): Unit

  /** Opening the target empties it, so call this first */
  private[io] def checkSources(target: IOPath, sources: Seq[IOPath]): Unit = sources
    .find(FileSystem.isSameFile(_, target))
    .foreach { source =>
      throw IOOperationException(s"Can't create ${target} from ${source}: both are the same file")
    }

  /** String-path overload of [[create]]. */
  def create(target: String, sources: Seq[String]): Unit = create(
    IOPath.parse(target),
    sources.map(IOPath.parse)
  )

  /**
    * Extracts all entries from a zip archive to the given destination directory.
    *
    * Intermediate directories are created as needed.
    *
    * @param archive
    *   The zip archive file path
    * @param destination
    *   The destination directory
    */
  def extract(archive: IOPath, destination: IOPath): Unit

  /** String-path overload of [[extract]]. */
  def extract(archive: String, destination: String): Unit = extract(
    IOPath.parse(archive),
    IOPath.parse(destination)
  )

  /**
    * Lists all entries in a zip archive without extracting.
    *
    * @param archive
    *   The zip archive file path
    * @return
    *   The list of zip entries
    */
  def list(archive: IOPath): Seq[ZipEntry]

  /** String-path overload of [[list]]. */
  def list(archive: String): Seq[ZipEntry] = list(IOPath.parse(archive))

end ZipApi

/**
  * An incremental CRC32 with the standard (gzip and zip) polynomial, for data that arrives in
  * pieces. Feeding the pieces in order gives the same value as [[CRC32.compute]] on the whole.
  *
  * {{{
  * val crc = CRC32()
  * crc.update(header)
  * crc.update(body, 0, bodyLength)
  * val checksum: Int = crc.value
  * }}}
  *
  * Not thread-safe.
  */
final class CRC32:
  private val state = CRC32Compat.Incremental()

  /** Adds `data(offset until offset + length)` to the checksum. */
  def update(data: Array[Byte], offset: Int, length: Int): this.type =
    if offset < 0 || length < 0 || offset > data.length - length then
      throw IndexOutOfBoundsException(
        s"offset ${offset} and length ${length} are out of an array of ${data.length}"
      )
    state.update(data, offset, length)
    this

  /** Adds all of `data` to the checksum. */
  def update(data: Array[Byte]): this.type = update(data, 0, data.length)

  /** The CRC32 of the bytes added since creation or the last [[reset]]; 0 when none were added. */
  def value: Int = state.value

  /** Starts over, as if no bytes were added. */
  def reset(): Unit = state.reset()

end CRC32

/**
  * CRC32 checksums with the standard (gzip and zip) polynomial: the platform's implementation where
  * there is one, and [[TableCRC32]] elsewhere. Use `CRC32()` for data that arrives in pieces.
  */
object CRC32:
  def compute(data: Array[Byte]): Int = compute(data, 0, data.length)

  def compute(data: Array[Byte], offset: Int, length: Int): Int = CRC32Compat.compute(
    data,
    offset,
    length
  )

end CRC32

/**
  * CRC32 in pure Scala, 8 bytes at a time: the tables advance each of 8 bytes past the ones after
  * it (slicing-by-8), so one step replaces eight dependent table lookups.
  */
private[io] object TableCRC32:
  private val Polynomial = 0xedb88320

  // Table k, at [256 * k, 256 * (k + 1)), holds the CRC of each byte followed by k zero bytes
  private val Tables: Array[Int] =
    val t = new Array[Int](256 * 8)
    var i = 0
    while i < 256 do
      var crc = i
      var j   = 0
      while j < 8 do
        if (crc & 1) != 0 then
          crc = (crc >>> 1) ^ Polynomial
        else
          crc = crc >>> 1
        j += 1
      t(i) = crc
      i += 1
    while i < t.length do
      val prev = t(i - 256)
      t(i) = (prev >>> 8) ^ t(prev & 0xff)
      i += 1
    t

  def compute(data: Array[Byte], offset: Int, length: Int): Int = update(0, data, offset, length)

  /** Continues the CRC32 `previous` of earlier bytes over `data(offset until offset + length)` */
  def update(previous: Int, data: Array[Byte], offset: Int, length: Int): Int =
    val t    = Tables
    var crc  = ~previous
    var i    = offset
    val end  = offset + length
    val end8 = offset + (length & ~7)
    while i < end8 do
      val lo =
        crc ^ (
          (data(i) & 0xff) |
            ((data(i + 1) & 0xff) << 8) |
            ((data(i + 2) & 0xff) << 16) |
            (data(i + 3) << 24)
        )
      crc =
        t(1792 + (lo & 0xff)) ^ t(1536 + ((lo >>> 8) & 0xff)) ^ t(1280 + ((lo >>> 16) & 0xff)) ^
          t(1024 + (lo >>> 24)) ^ t(768 + (data(i + 4) & 0xff)) ^ t(512 + (data(i + 5) & 0xff)) ^
          t(256 + (data(i + 6) & 0xff)) ^ t(data(i + 7) & 0xff)
      i += 8
    while i < end do
      crc = (crc >>> 8) ^ t((crc ^ data(i)) & 0xff)
      i += 1
    crc ^ 0xffffffff

end TableCRC32
