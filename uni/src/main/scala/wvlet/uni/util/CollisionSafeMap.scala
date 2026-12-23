package wvlet.uni.util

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

  /** Whether all keys are strings, and more than MaxShared of them share a hash code */
  private def collides(entries: scala.collection.Seq[(Any, Any)]): Boolean =
    val n = entries.size
    if n <= MaxShared then
      false
    else
      val hashes  = new Array[Int](n)
      val it      = entries.iterator
      var i       = 0
      var strings = true
      while strings && it.hasNext do
        it.next()._1 match
          case s: String =>
            hashes(i) = s.hashCode
            i += 1
          case _ =>
            strings = false
      strings && {
        java.util.Arrays.sort(hashes)
        var k = MaxShared
        while k < n && hashes(k) != hashes(k - MaxShared) do
          k += 1
        k < n
      }

  // The map starts with string keys only, but a Map[Any, V] may be asked for, or given, others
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
        case _ if a == b =>
          0
        case _ =>
          val c = Integer.compare(a.##, b.##)
          if c != 0 then
            c
          else
            String.valueOf(a).compareTo(String.valueOf(b))

end CollisionSafeMap
