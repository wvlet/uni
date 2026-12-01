package wvlet.uni.io

import wvlet.uni.io.codec.CodecException
import wvlet.uni.io.codec.CodecSizeLimitException
import wvlet.uni.io.codec.ZstdCompressor
import wvlet.uni.io.codec.Zstd as ZstdDecoder

/** Thrown when ZSTD data is malformed, fails its checksum, or needs a dictionary */
class ZstdException(message: String, cause: Throwable = null)
    extends java.io.IOException(message, cause)

/** Thrown when ZSTD data decompresses to more than `maxSize` bytes */
class ZstdSizeLimitException(val maxSize: Int, cause: Throwable = null)
    extends ZstdException(s"ZSTD data decompresses to more than ${maxSize} bytes", cause)

/**
  * Zstandard (RFC 8878) compression in pure Scala, for the JVM, Scala.js (including browsers), and
  * Scala Native. Data and files are held in memory as a whole. Dictionaries are not supported.
  */
object Zstd:
  /** The fastest compression level */
  final val MinLevel: Int = ZstdCompressor.MinLevel

  /** The largest level accepted. Levels 10 and above compress as level 9 */
  final val MaxLevel: Int = ZstdCompressor.MaxLevel

  /** The default compression level */
  final val DefaultLevel: Int = ZstdCompressor.DefaultLevel

  /** The default limit of the decompressed size: 256 MiB */
  final val DefaultMaxSize: Int = 256 * 1024 * 1024

  /**
    * Compresses the data into one ZSTD frame that records its size.
    *
    * @param data
    *   the data to compress
    * @param level
    *   the compression level, from 1 (fastest) to 22
    */
  def compress(data: Array[Byte], level: Int = DefaultLevel): Array[Byte] = ZstdCompressor.compress(
    data,
    data.length,
    level
  )

  /**
    * Decompresses all ZSTD frames in the data, verifying the checksums of frames that have one.
    *
    * @param data
    *   the compressed data
    * @param maxSize
    *   the largest decompressed size to accept, so a small input cannot exhaust memory. Outputs
    *   near 2 GiB fail regardless of this setting
    * @throws ZstdSizeLimitException
    *   when the data decompresses to more than `maxSize` bytes
    * @throws ZstdException
    *   when the data is malformed, fails its checksum, or needs a dictionary
    */
  def decompress(data: Array[Byte], maxSize: Int = DefaultMaxSize): Array[Byte] =
    require(maxSize >= 0, s"maxSize must not be negative: ${maxSize}")
    try
      ZstdDecoder.decompressUnknownSize(data, 0, data.length, maxSize, verifyChecksum = true)
    catch
      case e: CodecSizeLimitException =>
        throw ZstdSizeLimitException(e.maxSize, e)
      case e: CodecException =>
        throw ZstdException(e.getMessage, e)

  /** Compresses a file, reading it into memory, and creates or overwrites the target */
  def compressFile(source: IOPath, target: IOPath, level: Int): Unit = FileSystem.writeBytes(
    target,
    compress(FileSystem.readBytes(source), level)
  )

  /** Compresses a file at the default level */
  def compressFile(source: IOPath, target: IOPath): Unit = compressFile(
    source,
    target,
    DefaultLevel
  )

  /** String-path overload of compressFile */
  def compressFile(source: String, target: String, level: Int): Unit = compressFile(
    IOPath.parse(source),
    IOPath.parse(target),
    level
  )

  /** String-path overload of compressFile */
  def compressFile(source: String, target: String): Unit = compressFile(
    source,
    target,
    DefaultLevel
  )

  /**
    * Decompresses a file in memory, and creates or overwrites the target. Nothing is written when
    * decompression fails.
    *
    * @param maxSize
    *   the largest decompressed size to accept, as in [[decompress]]
    */
  def decompressFile(source: IOPath, target: IOPath, maxSize: Int): Unit = FileSystem.writeBytes(
    target,
    decompress(FileSystem.readBytes(source), maxSize)
  )

  /** Decompresses a file of up to [[DefaultMaxSize]] decompressed bytes */
  def decompressFile(source: IOPath, target: IOPath): Unit = decompressFile(
    source,
    target,
    DefaultMaxSize
  )

  /** String-path overload of decompressFile */
  def decompressFile(source: String, target: String, maxSize: Int): Unit = decompressFile(
    IOPath.parse(source),
    IOPath.parse(target),
    maxSize
  )

  /** String-path overload of decompressFile */
  def decompressFile(source: String, target: String): Unit = decompressFile(
    source,
    target,
    DefaultMaxSize
  )

end Zstd
