package wvlet.uni.util

import scala.collection.immutable.TreeMap
import scala.collection.immutable.VectorMap

/**
  * Builds maps from keys in untrusted input. Scala's immutable maps compare every pair of keys that
  * share a hash code, and such keys are easy to make ("Aa" and "BB"), so a small input could cost
  * seconds. When many different keys share a hash code, the map is a tree instead.
  *
  * This covers strings, numbers, times, binary, MessagePack values, and sequences and maps of them.
  * Keys of other types, such as case classes, always go to a hash map.
  */
private[uni] object CollisionSafeMap:
  /** The entries as a Map; the last value of a repeated key wins */
  def from[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if needsTree(entries, KeyOrdering.scalaKeys) then
      TreeMap.from(entries)(using KeyOrdering.scalaKeys.asInstanceOf[Ordering[K]])
    else
      entries.toMap

  /** As `from`, keeping the order of the entries unless many of them share a hash code */
  def ordered[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if needsTree(entries, KeyOrdering.scalaKeys) then
      TreeMap.from(entries)(using KeyOrdering.scalaKeys.asInstanceOf[Ordering[K]])
    else
      VectorMap.from(entries)

  /** A mutable java.util.Map; only the JVM's HashMap handles some shared hash codes on its own */
  def mutableJavaMap[K, V](entries: scala.collection.Seq[(K, V)]): java.util.Map[K, V] =
    val m =
      if needsTree(entries, KeyOrdering.javaKeys) then
        java.util.TreeMap[K, V](KeyOrdering.javaKeys.asInstanceOf[Ordering[K]])
      else
        java.util.HashMap[K, V](entries.size)
    entries.foreach((k, v) => m.put(k, v))
    m

  private def needsTree(entries: scala.collection.Seq[(Any, Any)], order: KeyOrdering): Boolean =
    order.needsTree(entries.size, entries.iterator.map(_._1))

end CollisionSafeMap
