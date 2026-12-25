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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
  * JVM implementation of gzip compression using java.util.zip.
  */
trait GzipCompat extends GzipApi:
  private val BufferSize = 8192

  override def compress(data: Array[Byte]): Array[Byte] =
    val baos = ByteArrayOutputStream()
    compress(data, baos, GZIPOutputStream(baos))

  override def compress(data: Array[Byte], level: Int): Array[Byte] =
    Gzip.checkLevel(level)
    val baos = ByteArrayOutputStream()
    compress(data, baos, LeveledGzipOutputStream(baos, level))

  private def compress(
      data: Array[Byte],
      baos: ByteArrayOutputStream,
      gzip: GZIPOutputStream
  ): Array[Byte] =
    try
      gzip.write(data)
      gzip.finish()
      baos.toByteArray
    finally
      gzip.close()

  override def decompress(data: Array[Byte]): Array[Byte] = decompress(data, Int.MaxValue - 8)

  override def decompress(data: Array[Byte], maxSize: Int): Array[Byte] =
    val bais = ByteArrayInputStream(data)
    // The default buffer of 512 bytes takes a zlib call for each 512 bytes of input
    val gzip = GZIPInputStream(bais, math.min(math.max(data.length, 512), 65536))
    try readDecoded(gzip, data, maxSize)
    finally gzip.close()

  override def compressFile(source: IOPath, target: IOPath): Unit =
    checkTarget(source, target)
    val fis  = FileInputStream(source.toString)
    val fos  = FileOutputStream(target.toString)
    val gzip = GZIPOutputStream(fos)
    try
      val buffer = Array.ofDim[Byte](BufferSize)
      var len    = fis.read(buffer)
      while len > 0 do
        gzip.write(buffer, 0, len)
        len = fis.read(buffer)
      gzip.finish()
    finally
      gzip.close()
      fis.close()

  override def decompressFile(source: IOPath, target: IOPath): Unit =
    checkTarget(source, target)
    val fis  = FileInputStream(source.toString)
    val gzip = GZIPInputStream(fis)
    val fos  = FileOutputStream(target.toString)
    try
      val buffer = Array.ofDim[Byte](BufferSize)
      var len    = gzip.read(buffer)
      while len > 0 do
        fos.write(buffer, 0, len)
        len = gzip.read(buffer)
    finally
      fos.close()
      gzip.close()

end GzipCompat

/** GZIPOutputStream takes no level, but leaves its deflater to subclasses */
private class LeveledGzipOutputStream(out: OutputStream, level: Int) extends GZIPOutputStream(out):
  `def`.setLevel(level)
