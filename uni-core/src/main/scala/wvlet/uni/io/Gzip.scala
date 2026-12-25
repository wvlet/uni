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

import java.io.InputStream

/**
  * Cross-platform gzip compression utilities.
  *
  * Platform implementations:
  *   - JVM: Uses java.util.zip.GZIPOutputStream/GZIPInputStream
  *   - Scala.js (Node.js): Uses Node's zlib module
  *   - Scala Native: Uses java.util.zip (requires linking to zlib)
  */
object Gzip extends GzipCompat:
  /** The fastest compression level */
  final val MinLevel: Int = 1

  /** The compression level with the smallest output */
  final val MaxLevel: Int = 9

  /** Fails unless `level` is one that [[compress]] takes */
  private[uni] def checkLevel(level: Int): Unit =
    if level < MinLevel || level > MaxLevel then
      throw IllegalArgumentException(s"gzip level must be ${MinLevel} to ${MaxLevel}: ${level}")

/**
  * Base trait for gzip operations. Platform-specific implementations extend this trait.
  */
trait GzipApi:
  /**
    * Compresses the given data using gzip.
    *
    * @param data
    *   The data to compress
    * @return
    *   The compressed data
    */
  def compress(data: Array[Byte]): Array[Byte]

  /**
    * Compresses the given data at a level from 1 (fastest) to 9 (smallest). `compress(data)` uses
    * zlib's default level, which is 6.
    */
  def compress(data: Array[Byte], level: Int): Array[Byte]

  /**
    * Decompresses the given gzip-compressed data.
    *
    * @param data
    *   The compressed data
    * @return
    *   The decompressed data
    */
  def decompress(data: Array[Byte]): Array[Byte]

  /**
    * Decompresses gzip data, failing with an IOException as soon as it decodes to more than
    * `maxSize` bytes. Use it for data from an untrusted source: a few KB of gzip can expand to GBs.
    */
  def decompress(data: Array[Byte], maxSize: Int): Array[Byte]

  /**
    * Compresses a file using gzip.
    *
    * Platform implementations use streaming where possible to avoid loading entire files into
    * memory.
    *
    * @param source
    *   The source file path
    * @param target
    *   The target file path (typically with .gz extension)
    * @throws IOOperationException
    *   if source and target are the same file, also through a link. The file is kept
    */
  def compressFile(source: IOPath, target: IOPath): Unit

  /** String-path overload of [[compressFile]]. */
  def compressFile(source: String, target: String): Unit = compressFile(
    IOPath.parse(source),
    IOPath.parse(target)
  )

  /**
    * Decompresses a gzip file.
    *
    * Platform implementations use streaming where possible to avoid loading entire files into
    * memory.
    *
    * @param source
    *   The compressed file path
    * @param target
    *   The target file path for decompressed content
    * @throws IOOperationException
    *   if source and target are the same file, also through a link. The file is kept
    */
  def decompressFile(source: IOPath, target: IOPath): Unit

  /** String-path overload of [[decompressFile]]. */
  def decompressFile(source: String, target: String): Unit = decompressFile(
    IOPath.parse(source),
    IOPath.parse(target)
  )

  /**
    * Reads what `in` decodes from the gzip bytes `data`, into an array sized by the length in the
    * trailer. That length is untrusted, and with several members it is only the last one's, so the
    * array starts at 4 times the input or 1 MiB at most, and grows as bytes decode.
    */
  private[io] def readDecoded(in: InputStream, data: Array[Byte], maxSize: Int): Array[Byte] =
    val limit = math.max(0, math.min(maxSize, Int.MaxValue - 8))
    val size  =
      if data.length < 4 then
        0L
      else
        val p = data.length - 4
        (data(p) & 0xffL) |
          ((data(p + 1) & 0xffL) << 8) |
          ((data(p + 2) & 0xffL) << 16) |
          ((data(p + 3) & 0xffL) << 24)
    val expected = math.min(size, limit.toLong)
    var out      = new Array[Byte](math.min(expected, math.max(1L << 20, data.length * 4L)).toInt)
    var pos      = 0
    var eos      = false
    while !eos do
      if pos < out.length then
        val n = in.read(out, pos, out.length - pos)
        if n <= 0 then
          eos = true
        else
          pos += n
      else
        // Full, which is the usual end: grow only when one more byte decodes
        val b = in.read()
        if b < 0 then
          eos = true
        else if pos >= limit then
          throw java.io.IOException(s"gzip data decompresses to more than ${maxSize} bytes")
        else
          val newSize =
            if expected > pos then
              math.min(expected, pos * 4L)
            else
              math.min(limit.toLong, math.max(pos * 2L, 1024L))
          out = java.util.Arrays.copyOf(out, newSize.toInt)
          out(pos) = b.toByte
          pos += 1
    if pos == out.length then
      out
    else
      java.util.Arrays.copyOf(out, pos)

  end readDecoded

  /** Opening the target empties it, so call this first */
  private[io] def checkTarget(source: IOPath, target: IOPath): Unit =
    if FileSystem.isSameFile(source, target) then
      throw IOOperationException(
        s"Can't write the gzip output of ${source} to ${target}: both are the same file"
      )

end GzipApi
