package wvlet.uni.io.codec

/**
  * The JVM has a fast loop for [[Lz4]] that depends on how C2 compiles it. Here the shared decoder
  * decodes every sequence.
  */
private[uni] object Lz4Loop:
  inline val enabled = false

  /** Decodes nothing: returns `ip` in the high 32 bits and `op` in the low 32 */
  def run(src: Array[Byte], ip: Int, end: Int, out: Array[Byte], outStart: Int, limit: Int): Long =
    (ip.toLong << 32) | outStart

end Lz4Loop
