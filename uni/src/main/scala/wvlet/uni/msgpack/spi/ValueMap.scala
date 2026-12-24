package wvlet.uni.msgpack.spi

import wvlet.uni.util.CollisionSafeMap

import scala.collection.immutable.ListMap
import scala.collection.mutable

private[uni] object ValueMap:
  /**
    * The most entries for a ListMap, which compares a new key with every earlier one but costs less
    * than a VectorMap up to about this size
    */
  private[spi] val MaxListMapSize = 40

  /**
    * A builder of a map that keeps the order of its entries, in about linear time. As with
    * CollisionSafeMap, the order is lost when many string keys share a hash code, and keys of other
    * types that share one still take quadratic time.
    *
    * @param maxSize
    *   the most entries that will be added. Nothing is allocated for it, so it may come from
    *   untrusted input.
    */
  def newBuilder(maxSize: Int): mutable.Builder[(Value, Value), Map[Value, Value]] =
    if maxSize <= MaxListMapSize then
      ListMap.newBuilder[Value, Value]
    else
      mutable.ArrayBuffer.newBuilder[(Value, Value)].mapResult(CollisionSafeMap.ordered(_))

end ValueMap
