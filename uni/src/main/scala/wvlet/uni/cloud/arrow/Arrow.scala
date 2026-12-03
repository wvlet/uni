package wvlet.uni.cloud.arrow

import wvlet.uni.cloud.parquet.ByteSource
import wvlet.uni.cloud.parquet.ColumnBatch
import wvlet.uni.cloud.parquet.ParquetSchema

import wvlet.uni.io.IOPath

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Body compression of Arrow record batches */
enum ArrowCompression:
  case NONE,
    LZ4_FRAME,
    ZSTD

/**
  * Options of [[Arrow]] writers.
  *
  * @param compression
  *   record batch body compression; NONE by default, since many readers decode uncompressed batches
  *   without copying
  * @param compressionLevel
  *   the ZSTD level (1 to 22); the codec default when not set
  * @param binaryAsString
  *   write BYTE_ARRAY columns without a logical type as utf8
  * @param metadata
  *   custom metadata of the schema
  * @param alignment
  *   the byte boundary (8 or 64) every message body and buffer starts on; 64 matches SIMD widths
  *   and cache lines, as the Arrow spec recommends
  */
case class ArrowWriteOptions(
    compression: ArrowCompression = ArrowCompression.NONE,
    compressionLevel: Option[Int] = None,
    binaryAsString: Boolean = false,
    metadata: Map[String, String] = Map.empty,
    alignment: Int = 8
):
  def withCompression(c: ArrowCompression): ArrowWriteOptions = copy(compression = c)

  /** Sets the codec and its level, as in `withCompression(ArrowCompression.ZSTD, 9)` */
  def withCompression(c: ArrowCompression, level: Int): ArrowWriteOptions = copy(
    compression = c,
    compressionLevel = Some(level)
  )

  def noCompression(): ArrowWriteOptions = copy(compression = ArrowCompression.NONE)

  /** Sets the ZSTD level (1 to 22); only ZSTD takes one */
  def withCompressionLevel(level: Int): ArrowWriteOptions     = copy(compressionLevel = Some(level))
  def noCompressionLevel(): ArrowWriteOptions                 = copy(compressionLevel = None)
  def withBinaryAsString(b: Boolean): ArrowWriteOptions       = copy(binaryAsString = b)
  def withMetadata(m: Map[String, String]): ArrowWriteOptions = copy(metadata = m)
  def noMetadata(): ArrowWriteOptions                         = copy(metadata = Map.empty)

  /** Aligns message bodies and buffers to 8 (the default) or 64 bytes */
  def withAlignment(bytes: Int): ArrowWriteOptions = copy(alignment = bytes)

  private[arrow] def validate(): Unit =
    if alignment != 8 && alignment != 64 then
      throw IllegalArgumentException(s"Arrow alignment must be 8 or 64: ${alignment}")
    compressionLevel.foreach { level =>
      if compression != ArrowCompression.ZSTD then
        throw IllegalArgumentException(s"${compression} takes no compression level")
      if level < 1 || level > 22 then
        throw IllegalArgumentException(s"ZSTD level must be 1 to 22: ${level}")
    }

end ArrowWriteOptions

object ArrowWriteOptions:
  val default: ArrowWriteOptions = ArrowWriteOptions()

/**
  * Writes [[ColumnBatch]]es as Apache Arrow IPC, for delivering results to Arrow readers such as
  * pyarrow, pandas, polars, Arrow JS, and ADBC clients. Pure Scala on every platform.
  *
  * {{{
  * val file   = Parquet.open(path)
  * val writer = Arrow.newStreamWriter(out, file.schema)
  * file.readBatches().foreach(writer.write)
  * writer.close()
  * }}}
  *
  * The stream format suits HTTP responses and sockets (media type [[StreamMediaType]]); the file
  * format adds a footer so readers can seek to any batch.
  *
  * The schema is a [[ParquetSchema]], mapped by [[ArrowSchema.fromParquet]], or an [[ArrowSchema]]
  * written as given, whose batches hold the vectors [[ArrowSchema.toParquet]] describes. The latter
  * lets engines with their own column arrays write them without describing them as Parquet.
  */
object Arrow:
  /** The media type of the Arrow IPC stream format */
  val StreamMediaType: String = "application/vnd.apache.arrow.stream"

  /** The media type of the Arrow IPC file format */
  val FileMediaType: String = "application/vnd.apache.arrow.file"

  /** A writer of the stream format. Throws [[ArrowException]] for a schema it cannot map. */
  def newStreamWriter(
      out: OutputStream,
      schema: ParquetSchema | ArrowSchema,
      options: ArrowWriteOptions = ArrowWriteOptions.default
  ): ArrowWriter = create(out, schema, options, fileFormat = false)

  /** A writer of the file format (`.arrow` files) */
  def newFileWriter(
      out: OutputStream,
      schema: ParquetSchema | ArrowSchema,
      options: ArrowWriteOptions = ArrowWriteOptions.default
  ): ArrowWriter = create(out, schema, options, fileFormat = true)

  /** The batches as one stream in memory */
  def toStreamBytes(
      schema: ParquetSchema | ArrowSchema,
      batches: IterableOnce[ColumnBatch],
      options: ArrowWriteOptions = ArrowWriteOptions.default
  ): Array[Byte] = toBytes(schema, batches, options, fileFormat = false)

  /** The batches as one file in memory */
  def toFileBytes(
      schema: ParquetSchema | ArrowSchema,
      batches: IterableOnce[ColumnBatch],
      options: ArrowWriteOptions = ArrowWriteOptions.default
  ): Array[Byte] = toBytes(schema, batches, options, fileFormat = true)

  /**
    * Reads a stream: the schema now, then the record batches with
    * [[ArrowStreamReader.readBatches]]. Throws [[ArrowException]] for a type the reader does not
    * support or corrupt data.
    */
  def openStream(in: InputStream): ArrowStreamReader =
    try
      ArrowStreamReader(in)
    catch
      case e: Throwable =>
        in.close()
        throw e

  /** Opens a local `.arrow` file (JVM, Scala Native, and Node.js) */
  def openFile(path: IOPath): ArrowFileReader = openFile(ByteSource.ofFile(path))
  def openFile(path: String): ArrowFileReader = openFile(IOPath.parse(path))

  /** Opens a file held in memory */
  def openFile(bytes: Array[Byte]): ArrowFileReader = openFile(ByteSource.ofBytes(bytes))

  /** Opens a file from any source that reads byte ranges, such as an object store */
  def openFile(source: ByteSource): ArrowFileReader =
    try
      ArrowFileReader(source)
    catch
      case e: Throwable =>
        source.close()
        throw e

  private def toBytes(
      schema: ParquetSchema | ArrowSchema,
      batches: IterableOnce[ColumnBatch],
      options: ArrowWriteOptions,
      fileFormat: Boolean
  ): Array[Byte] =
    val out = ByteArrayOutputStream()
    val w   = create(out, schema, options, fileFormat)
    w.writeAll(batches)
    w.close()
    out.toByteArray

  private def create(
      out: OutputStream,
      schema: ParquetSchema | ArrowSchema,
      options: ArrowWriteOptions,
      fileFormat: Boolean
  ): ArrowWriter =
    options.validate()
    schema match
      case p: ParquetSchema =>
        ArrowWriter(out, p, None, options, fileFormat)
      case a: ArrowSchema =>
        ArrowWriter(out, a.toParquet, Some(a), options, fileFormat)

end Arrow
