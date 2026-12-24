package wvlet.uni.util

import wvlet.uni.msgpack.spi.Value.StringValue

import scala.collection.immutable.TreeMap
import scala.collection.immutable.VectorMap

/**
  * Builds maps from names in untrusted input. Scala's immutable maps compare every pair of keys
  * that share a hash code, and such strings are easy to make ("Aa" and "BB"), so a small input
  * could cost seconds. When many string keys share a hash code, the map is a TreeMap instead.
  */
private[uni] object CollisionSafeMap:
  /** The most keys that may share a hash code in a hash map */
  private[util] val MaxShared = 32

  /** The entries as a Map; the last value of a repeated key wins */
  def from[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if collides(entries) then
      TreeMap.from(entries)(using ordering[K])
    else
      entries.toMap

  /** As `from`, keeping the order of the entries unless many of them share a hash code */
  def ordered[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if collides(entries) then
      TreeMap.from(entries)(using ordering[K])
    else
      VectorMap.from(entries)

  /** A mutable java.util.Map; only the JVM's HashMap handles shared hash codes on its own */
  def mutableJavaMap[K, V](entries: scala.collection.Seq[(K, V)]): java.util.Map[K, V] =
    val m =
      if collides(entries) then
        java.util.TreeMap[K, V](ordering[K])
      else
        java.util.HashMap[K, V](entries.size)
    entries.foreach((k, v) => m.put(k, v))
    m

  /** Whether more than MaxShared string keys share a hash code */
  private def collides(entries: scala.collection.Seq[(Any, Any)]): Boolean =
    val n = entries.size
    if n <= MaxShared then
      false
    else
      val hashes  = new Array[Int](n)
      var strings = 0
      entries.foreach {
        case (s: String, _) =>
          hashes(strings) = s.hashCode
          strings += 1
        case (s: StringValue, _) =>
          hashes(strings) = s.v.hashCode
          strings += 1
        case _ =>
      }
      java.util.Arrays.sort(hashes, 0, strings)
      var k = MaxShared
      while k < strings && hashes(k) != hashes(k - MaxShared) do
        k += 1
      k < strings

  // A Map[Any, V] may also hold, or be asked for, keys that aren't strings
  private def ordering[K]: Ordering[K] = AnyKeyOrdering.asInstanceOf[Ordering[K]]

  private object AnyKeyOrdering extends Ordering[Any]:
    def compare(a: Any, b: Any): Int =
      (a, b) match
        case (x: String, y: String) =>
          x.compareTo(y)
        case (_: String, _) =>
          1
        case (_, _: String) =>
          -1
        case (x: StringValue, y: StringValue) =>
          x.v.compareTo(y.v)
        case (_: StringValue, _) =>
          1
        case (_, _: StringValue) =>
          -1
        case _ if a == b =>
          0
        case _ =>
          val c = Integer.compare(a.##, b.##)
          if c != 0 then
            c
          else
            String.valueOf(a).compareTo(String.valueOf(b))

end CollisionSafeMap
