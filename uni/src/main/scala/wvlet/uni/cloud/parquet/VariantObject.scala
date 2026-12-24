package wvlet.uni.cloud.parquet

import wvlet.uni.util.CollisionSafeMap

import scala.annotation.unchecked.uncheckedVariance
import scala.collection.immutable.AbstractMap
import scala.collection.immutable.SeqMap
import scala.collection.mutable

/**
  * The fields of a decoded VARIANT object. The toString of Scala's maps calls about 15 methods per
  * level, which overflows the JVM's default 1 MB stack at [[Variant.MaxDepth]] levels before the
  * JIT compiles them. This one calls one method per level.
  */
private[parquet] final class VariantObject[+V](fields: Map[String, V])
    extends AbstractMap[String, V]
    with SeqMap[String, V]
    with Serializable:

  override def get(key: String): Option[V]             = fields.get(key)
  override def iterator: Iterator[(String, V)]         = fields.iterator
  override def size: Int                               = fields.size
  override def knownSize: Int                          = fields.knownSize
  override def removed(key: String): SeqMap[String, V] = VariantObject(fields.removed(key))
  override def updated[V1 >: V](key: String, value: V1): SeqMap[String, V1] = VariantObject(
    fields.updated(key, value)
  )

  // filter, take, and the like build their result with these
  override protected def fromSpecific(
      entries: IterableOnce[(String, V @uncheckedVariance)]
  ): SeqMap[String, V] = VariantObject(CollisionSafeMap.ordered(entries.iterator.toSeq))

  override protected def newSpecificBuilder
      : mutable.Builder[(String, V @uncheckedVariance), SeqMap[String, V]] = mutable
    .ArrayBuffer
    .newBuilder[(String, V)]
    .mapResult(fromSpecific(_))

  override def toString: String =
    val sb = StringBuilder()
    VariantObject.append(sb, this)
    sb.toString

end VariantObject

private object VariantObject:
  private def append(sb: StringBuilder, value: Any): Unit =
    value match
      case o: VariantObject[?] =>
        sb.append("Map(")
        val it = o.iterator
        while it.hasNext do
          val (k, v) = it.next()
          sb.append(k).append(" -> ")
          append(sb, v)
          if it.hasNext then
            sb.append(", ")
        sb.append(")")
      case a: Vector[?] =>
        sb.append("Vector(")
        val it = a.iterator
        while it.hasNext do
          append(sb, it.next())
          if it.hasNext then
            sb.append(", ")
        sb.append(")")
      case other =>
        sb.append(other)

end VariantObject
