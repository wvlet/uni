package wvlet.uni.cloud.iceberg

import java.nio.charset.StandardCharsets
import java.time.LocalDate
import scala.util.hashing.MurmurHash3

/**
  * Apache Iceberg's `bucket[N]` partition transform: a value's 32-bit Murmur3 hash (x86, seed 0) of
  * its single-value bytes, as non-negative modulo N. Ints, longs, and dates (as days) hash as an
  * 8-byte little-endian long, strings as UTF-8 bytes, and binary values as their bytes, so a reader
  * or writer of any engine puts a value in the same bucket
  */
object IcebergBucket:
  /** The Iceberg bucket hash of a non-null Int, Long, LocalDate, String, or Array[Byte] */
  def hash(value: Any): Int =
    value match
      case i: Int =>
        hashLong(i.toLong)
      case l: Long =>
        hashLong(l)
      case d: LocalDate =>
        hashLong(d.toEpochDay)
      case s: String =>
        MurmurHash3.bytesHash(s.getBytes(StandardCharsets.UTF_8), 0)
      case b: Array[Byte] =>
        MurmurHash3.bytesHash(b, 0)
      case other =>
        throw IllegalArgumentException(
          s"Iceberg bucket transforms take ints, longs, dates, strings, or binary: ${other}"
        )

  /** The bucket of a non-null value among `buckets` */
  def of(value: Any, buckets: Int): Int = (hash(value) & Int.MaxValue) % buckets

  /** The bucket count of a `bucket[N]` transform name, or None for another transform */
  def countOf(transform: String): Option[Int] =
    if transform.startsWith("bucket[") && transform.endsWith("]") then
      transform.substring(7, transform.length - 1).toIntOption.filter(_ > 0)
    else
      None

  /** The transform name of `buckets` buckets */
  def transformName(buckets: Int): String = s"bucket[${buckets}]"

  // bytesHash of the 8 little-endian bytes, as two 4-byte blocks without allocating them
  private def hashLong(v: Long): Int =
    val h = MurmurHash3.mix(MurmurHash3.mix(0, v.toInt), (v >>> 32).toInt)
    MurmurHash3.finalizeHash(h, 8)

end IcebergBucket
