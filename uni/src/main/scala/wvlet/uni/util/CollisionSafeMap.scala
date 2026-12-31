package wvlet.uni.util

import scala.collection.AbstractMapView
import scala.collection.immutable.ListMap
import scala.collection.immutable.TreeMap
import scala.collection.immutable.VectorMap
import scala.collection.mutable.ArrayBuffer

/**
  * Builds maps from keys in untrusted input. Scala's immutable maps compare every pair of keys that
  * share a hash code, and such keys are easy to make ("Aa" and "BB"), so a small input could cost
  * seconds. When many different keys share a hash code, the map is a tree instead.
  *
  * This covers strings, numbers, times, binary, MessagePack values, and sequences, maps, options,
  * eithers, and tuples of them. Nothing is known about the equality of other types, such as case
  * classes, so they always go to a hash map. When too many of those share a hash code, building the
  * map fails with an IllegalArgumentException.
  */
private[uni] object CollisionSafeMap:
  /** Up to this size, comparing every pair of keys is as fast as a hash map */
  private val MaxPairwise = 100

  /** The entries as a Map; the last value of a repeated key wins */
  def from[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if needsTree(entries, KeyOrdering.scalaKeys) then
      TreeMap.from(entries)(using KeyOrdering.scalaKeys.asInstanceOf[Ordering[K]])
    else
      entries.toMap

  /** The entries of all maps; the last value of a repeated key wins */
  def merged[K, V](maps: Map[K, V]*): Map[K, V] = from(maps.flatMap(_.iterator))

  /** As `from`, keeping the order of the entries unless many of them share a hash code */
  def ordered[K, V](entries: scala.collection.Seq[(K, V)]): Map[K, V] =
    if needsTree(entries, KeyOrdering.scalaKeys) then
      TreeMap.from(entries)(using KeyOrdering.scalaKeys.asInstanceOf[Ordering[K]])
    else
      VectorMap.from(entries)

  /**
    * The entries as a ListMap, which compares every pair of keys when it is built from entries that
    * may repeat a key. Keys of unknown types still take that time, since only `==` tells whether
    * two of them are one key
    */
  def listMap[K, V](entries: scala.collection.Seq[(K, V)]): ListMap[K, V] =
    if entries.size <= MaxPairwise || !entries.forall((k, _) => KeyOrdering.isKnown(k)) then
      ListMap.from(entries)
    else if needsTree(entries, KeyOrdering.scalaKeys) then
      val places   = java.util.TreeMap[K, Int](KeyOrdering.scalaKeys.asInstanceOf[Ordering[K]])
      val distinct = ArrayBuffer.empty[(K, V)]
      entries.foreach { (k, v) =>
        val i = places.getOrDefault(k, -1)
        if i < 0 then
          places.put(k, distinct.size)
          distinct += k -> v
        else
          distinct(i) = distinct(i)._1 -> v
      }
      // ListMap.from trusts the keys of a map view to be distinct
      ListMap.from(
        new AbstractMapView[K, V]:
          override def get(key: K): Option[V] = distinct
            .lift(places.getOrDefault(key, -1))
            .map(_._2)
          override def iterator: Iterator[(K, V)] = distinct.iterator
      )
    else
      // Not a LinkedHashMap: many different hash codes can share one of its buckets
      ListMap.from(VectorMap.from(entries))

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
