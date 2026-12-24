package wvlet.uni.cloud.parquet

import org.scalajs.dom
import wvlet.uni.io.IOOperationException
import wvlet.uni.io.IOPath
import wvlet.uni.io.Opfs
import wvlet.uni.io.OpfsFile
import wvlet.uni.rx.Rx

import scala.concurrent.ExecutionContext
import scala.scalajs.js
import scala.scalajs.js.typedarray.ArrayBuffer
import scala.scalajs.js.typedarray.Int8Array

/**
  * A Parquet file held in a browser `Blob` or `File`, read slice by slice, so opening a large file
  * reads only its footer.
  */
object BlobSource:
  def apply(blob: dom.Blob, name: String = "blob"): AsyncByteSource = BlobByteSource(blob, name)

  /**
    * Opens a file in the browser's origin private file system. Fails with
    * [[wvlet.uni.io.NoSuchFileException]] if it doesn't exist. The source keeps the file it opened:
    * if that file is rewritten or deleted later, open it again. Don't change the file in place with
    * [[wvlet.uni.io.Opfs.openSync]] while reading it: reads may mix old and new bytes.
    */
  def ofOpfs(path: IOPath): Rx[AsyncByteSource] = Opfs
    .file(path)
    .map(file => BlobSource(file, s"opfs:${path}"))

  def ofOpfs(path: String): Rx[AsyncByteSource] = ofOpfs(IOPath.parse(path))

  /**
    * Opens a file in the origin private file system for synchronous reads, in a dedicated worker.
    * Until the source is closed, writing or deleting the file fails. See
    * [[wvlet.uni.io.Opfs.openSyncForRead]].
    */
  def ofOpfsSync(path: IOPath): Rx[ByteSource] = Opfs
    .openSyncForRead(path)
    .map(file => OpfsByteSource(file))

  def ofOpfsSync(path: String): Rx[ByteSource] = ofOpfsSync(IOPath.parse(path))

private[parquet] final class BlobByteSource(blob: dom.Blob, val name: String)
    extends AsyncByteSource:
  private given ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.queue

  private def size: Long = blob.size.toLong

  private def slice(start: Long, end: Long): Rx[Array[Byte]] =
    val buf = blob.slice(start.toDouble, end.toDouble).arrayBuffer()
    Rx.future(
      buf
        .toFuture
        .transform(
          b => toBytes(b),
          e => ParquetException(s"Failed to read ${name}: ${e.getMessage}", e)
        )
    )

  private def toBytes(b: ArrayBuffer): Array[Byte] = js.typedarray.int8Array2ByteArray(Int8Array(b))

  def readAsync(offset: Long, length: Int): Rx[Array[Byte]] =
    if offset < 0 || length < 0 || length > size - offset then
      Rx.exception(
        ParquetException.corrupt(s"range [${offset}, ${offset + length}) is outside ${name}")
      )
    else
      slice(offset, offset + length)

  def readTailAsync(length: Int): Rx[(Array[Byte], Long)] =
    val total = size
    val n     = math.min(total, length.toLong)
    slice(total - n, total).map(b => (b, total))

end BlobByteSource

private[parquet] final class OpfsByteSource(file: OpfsFile) extends ByteSource:
  def name: String = s"opfs:${file.path}"
  val size: Long   = file.size

  override private[parquet] def readsSmallRanges: Boolean = true

  def read(offset: Long, length: Int): Array[Byte] =
    if offset < 0 || length < 0 || length > size - offset then
      throw ParquetException.corrupt(s"range [${offset}, ${offset + length}) is outside ${name}")
    try
      file.read(offset, length)
    catch
      case e: IOOperationException =>
        throw ParquetException(s"Failed to read ${name}: ${e.getMessage}", e)

  override def close(): Unit = file.close()
