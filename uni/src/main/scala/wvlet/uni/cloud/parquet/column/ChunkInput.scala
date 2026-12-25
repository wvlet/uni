package wvlet.uni.cloud.parquet.column

import wvlet.uni.cloud.parquet.ByteSource
import wvlet.uni.cloud.parquet.ParquetException

/**
  * The bytes of one column chunk, which may be larger than an array. A page is always read as one
  * contiguous range, since a page's size is an i32 in the format.
  */
private[parquet] trait ChunkInput:
  def length: Long

  /**
    * Bytes [pos, pos + len) of the chunk as one contiguous range: an array that holds `pos` at
    * [[offset]]. The caller keeps the range inside the chunk. The array may be reused by later
    * calls. Returning the offset separately keeps the page-read path from boxing a tuple.
    */
  def bytes(pos: Long, len: Int): Array[Byte]

  /** The most bytes to ask for at first when reading a page header, whose size isn't known */
  def headerBytes: Int = ChunkInput.MaxHeaderRead

  /** The offset of `pos` in the array the last [[bytes]] call returned */
  def offset: Int

private[parquet] object ChunkInput:
  final val MaxHeaderRead = 64 * 1024

  /** A chunk held in a fetched range of the file */
  final class OfArray(buf: Array[Byte], start: Int, val length: Long) extends ChunkInput:
    var offset: Int                             = 0
    def bytes(pos: Long, len: Int): Array[Byte] =
      offset = start + pos.toInt
      buf

  /**
    * A chunk fetched in consecutive segments of `segmentSize` bytes (the last may be shorter). A
    * range that crosses segments is copied into a new array.
    */
  final class OfSegments(segments: IndexedSeq[Array[Byte]], segmentSize: Int, val length: Long)
      extends ChunkInput:
    var offset: Int                             = 0
    def bytes(pos: Long, len: Int): Array[Byte] =
      val i   = (pos / segmentSize).toInt
      val off = (pos % segmentSize).toInt
      if off + len <= segments(i).length then
        offset = off
        segments(i)
      else
        val out    = new Array[Byte](len)
        var copied = 0
        var seg    = i
        var from   = off
        while copied < len do
          val s = segments(seg)
          val n = math.min(len - copied, s.length - from)
          System.arraycopy(s, from, out, copied, n)
          copied += n
          seg += 1
          from = 0
        offset = 0
        out

  /**
    * A chunk read on demand, one window of at least `windowSize` bytes at a time, so only the
    * window being decoded is in memory. A source that reads into a buffer reuses one for all of
    * them.
    */
  final class Windowed(source: ByteSource, start: Long, val length: Long, windowSize: Int)
      extends ChunkInput:
    // The window is the first windowLength bytes of the array
    private var windowStart                     = 0L
    private var window                          = Array.emptyByteArray
    private var windowLength                    = 0
    override def headerBytes: Int               = math.min(windowSize, MaxHeaderRead)
    var offset: Int                             = 0
    def bytes(pos: Long, len: Int): Array[Byte] =
      if pos >= windowStart && pos + len <= windowStart + windowLength then
        offset = (pos - windowStart).toInt
        window
      else
        val n = math.min(length - pos, math.max(len.toLong, windowSize.toLong)).toInt
        windowLength = 0
        if source.readsInto then
          if window.length < n then
            // Drop the old window before allocating the next one
            window = Array.emptyByteArray
            window = new Array[Byte](n)
          source.readInto(start + pos, n, window)
          windowLength = n
        else
          window = Array.emptyByteArray
          window = source.read(start + pos, n)
          windowLength = window.length
        windowStart = pos
        if windowLength < len then
          throw ParquetException.corrupt(
            s"the file ended before offset ${start + pos + len} of a column chunk"
          )
        offset = 0
        window

  end Windowed

end ChunkInput
