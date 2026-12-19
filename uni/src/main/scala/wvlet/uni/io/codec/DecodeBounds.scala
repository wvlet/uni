package wvlet.uni.io.codec

/**
  * Checks shared by the decoders, so that compressed bytes from an untrusted file cannot make a
  * decoder allocate far more than the input can encode, or touch memory outside its arrays.
  */
private[uni] object DecodeBounds:

  /**
    * Declared output sizes up to this many bytes are allocated at once. Larger ones start smaller
    * and grow as bytes decode, so a header that lies about its size costs only what the input
    * really decodes to.
    */
  final val EagerAllocation: Int = 1 << 20

  /**
    * Fails unless `length` input bytes of a format that expands at most `ratio` times can decode to
    * `size` bytes. A negative `size` fails too.
    */
  def checkExpansion(codec: String, length: Int, size: Long, ratio: Long): Unit =
    if size < 0 || size > math.max(0, length).toLong * ratio + 64 then
      throw CodecException.corrupt(s"${codec}: ${length} bytes cannot decode to ${size} bytes")

  /**
    * Fails unless `[offset, offset + length)` lies inside an array of `size` bytes. Written so that
    * no sum can overflow: on Scala Native, decoders read memory without bounds checks.
    */
  def checkRange(codec: String, size: Int, offset: Int, length: Int): Unit =
    if !inRange(size, offset, length) then
      throw IndexOutOfBoundsException(
        s"${codec}: range ${offset} + ${length} is outside an array of ${size} bytes"
      )

  /** Whether `[offset, offset + length)` lies inside `[0, size)`, with no overflowing sum */
  inline def inRange(size: Int, offset: Int, length: Int): Boolean =
    offset >= 0 && length >= 0 && length <= size - offset

  /** The first capacity of an output buffer that may grow to `size` bytes */
  def initialCapacity(size: Int, inputLength: Int): Int =
    if size <= EagerAllocation then
      size
    else
      math.min(size.toLong, math.max(EagerAllocation.toLong, inputLength.toLong * 4)).toInt

end DecodeBounds
