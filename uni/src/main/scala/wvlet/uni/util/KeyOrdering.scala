package wvlet.uni.util

import wvlet.uni.msgpack.spi.Value
import wvlet.uni.msgpack.spi.Value.*

import java.math.BigDecimal as JBigDecimal
import java.time.Instant
import java.util.UUID
import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration

/**
  * A total order of the keys that decoders produce, for trees that replace a hash map or set whose
  * keys share hash codes. Two keys compare as 0 only when `same` says that they are equal.
  *
  * @param cooperative
  *   true for Scala's `==`, where 1, 1L, and 1.0 are one key; false for `equals`, as java.util
  *   collections compare keys
  */
private[util] class KeyOrdering private (cooperative: Boolean) extends Ordering[Any]:
  import KeyOrdering.*

  private def same(a: Any, b: Any): Boolean =
    if cooperative then
      a == b
    else
      java.util.Objects.equals(a, b)

  private def hash(key: Any): Int =
    if cooperative then
      key.##
    else
      java.util.Objects.hashCode(key)

  def compare(a: Any, b: Any): Int =
    val c =
      if cooperative then
        content(a, b)
      else
        val k = Integer.compare(numberKind(a), numberKind(b))
        if k != 0 then
          k
        else
          (a, b) match
            case (x: Double, y: Double) =>
              java.lang.Double.compare(x, y)
            case (x: Float, y: Float) =>
              java.lang.Float.compare(x, y)
            case _ =>
              content(a, b)
    if c != 0 || same(a, b) then
      c
    else
      // Different keys with the same content, such as NaN or two arrays
      val i = Integer.compare(System.identityHashCode(a), System.identityHashCode(b))
      if i != 0 then
        i
      else
        1

  /**
    * Whether more than MaxShared different keys share a hash code, and a tree in this order can
    * hold all the keys
    */
  def needsTree(size: Int, keys: => Iterator[Any]): Boolean =
    size > MaxShared && repeatsHash(size, keys) && sharesHash(keys) && keys.forall(isKnown)

  /** Whether a hash code occurs more than MaxShared times. Fast, but equal keys count too */
  private def repeatsHash(size: Int, keys: Iterator[Any]): Boolean =
    val hashes = new Array[Int](size)
    var n      = 0
    keys.foreach { k =>
      hashes(n) = hash(k)
      n += 1
    }
    java.util.Arrays.sort(hashes)
    var i = MaxShared
    while i < n && hashes(i) != hashes(i - MaxShared) do
      i += 1
    i < n

  private def sharesHash(keys: Iterator[Any]): Boolean =
    val distinct = mutable.HashMap.empty[Int, mutable.ArrayBuffer[Any]]
    keys.exists { k =>
      val sharing = distinct.getOrElseUpdate(hash(k), mutable.ArrayBuffer.empty)
      if !sharing.exists(same(_, k)) then
        sharing += k
      sharing.size > MaxShared
    }

end KeyOrdering

private[util] object KeyOrdering:
  /** The most different keys that may share a hash code in a hash map or set */
  val MaxShared = 32

  /** For Scala collections */
  val scalaKeys: KeyOrdering = KeyOrdering(cooperative = true)

  /** For java.util collections */
  val javaKeys: KeyOrdering = KeyOrdering(cooperative = false)

  // Values of different ranks are never equal
  private inline val UnknownRank = -1

  private def rank(key: Any): Int =
    key match
      case _: String =>
        21
      case _: ULID =>
        20
      case _: StringValue =>
        19
      case _: LongValue =>
        18
      case null =>
        0
      case _: Boolean =>
        1
      case _: Byte | _: Short | _: Char | _: Int | _: Long | _: Float | _: Double | _: BigInt |
          _: BigDecimal =>
        2
      case _: Instant =>
        3
      case _: UUID =>
        4
      case _: FiniteDuration =>
        5
      case _: Array[?] =>
        6
      case _: scala.collection.Seq[?] =>
        7
      case _: scala.collection.Map[?, ?] =>
        8
      case NilValue =>
        9
      case _: BooleanValue =>
        10
      case _: BigIntegerValue =>
        11
      case _: DoubleValue =>
        12
      case _: BinaryValue =>
        13
      case _: ExtensionValue =>
        14
      case _: TimestampValue =>
        15
      case _: ArrayValue =>
        16
      case _: MapValue =>
        17
      case _ =>
        UnknownRank

  /** Whether `content` tells every two different keys of this kind apart */
  private def isKnown(key: Any): Boolean =
    key match
      case s: scala.collection.Seq[?] =>
        s.forall(isKnown)
      case m: scala.collection.Map[?, ?] =>
        m.forall((k, v) => isKnown(k) && isKnown(v))
      case ArrayValue(elems) =>
        elems.forall(isKnown)
      case MapValue(entries) =>
        isKnown(entries)
      case _ =>
        rank(key) != UnknownRank

  private def numberKind(key: Any): Int =
    key match
      case _: Byte =>
        1
      case _: Short =>
        2
      case _: Int =>
        3
      case _: Long =>
        4
      case _: Float =>
        5
      case _: Double =>
        6
      case _: Char =>
        7
      case _: BigInt =>
        8
      case _: BigDecimal =>
        9
      case _ =>
        0

  /**
    * Compares the type, then the content. 0 for equal keys, and for those that no content tells
    * apart: NaN, arrays, which are equal only to themselves, and keys that hold them
    */
  private def content(a: Any, b: Any): Int =
    (a, b) match
      case (x: String, y: String) =>
        x.compareTo(y)
      case (x: StringValue, y: StringValue) =>
        x.v.compareTo(y.v)
      case (x: LongValue, y: LongValue) =>
        java.lang.Long.compare(x.v, y.v)
      case _ =>
        val ra = rank(a)
        val rb = rank(b)
        if ra != rb then
          Integer.compare(ra, rb)
        else if ra == 2 then
          compareNumbers(a, b)
        else
          sameRank(a, b)

  private def sameRank(a: Any, b: Any): Int =
    (a, b) match
      case (x: Boolean, y: Boolean) =>
        java.lang.Boolean.compare(x, y)
      case (x: Instant, y: Instant) =>
        x.compareTo(y)
      case (x: UUID, y: UUID) =>
        x.compareTo(y)
      case (x: FiniteDuration, y: FiniteDuration) =>
        x.compare(y)
      case (x: ULID, y: ULID) =>
        x.compare(y)
      case (x: scala.collection.Seq[?], y: scala.collection.Seq[?]) =>
        compareAll(x, y)
      case (x: scala.collection.Map[?, ?], y: scala.collection.Map[?, ?]) =>
        compareMaps(x, y)
      case (x: BooleanValue, y: BooleanValue) =>
        java.lang.Boolean.compare(x.v, y.v)
      case (x: BigIntegerValue, y: BigIntegerValue) =>
        x.v.compareTo(y.v)
      case (x: DoubleValue, y: DoubleValue) =>
        compareDoubles(x.v, y.v)
      case (x: BinaryValue, y: BinaryValue) =>
        compareBytes(x.v, y.v)
      case (x: ExtensionValue, y: ExtensionValue) =>
        val c = java.lang.Byte.compare(x.extType, y.extType)
        if c != 0 then
          c
        else
          compareBytes(x.v, y.v)
      case (x: TimestampValue, y: TimestampValue) =>
        x.v.compareTo(y.v)
      case (x: ArrayValue, y: ArrayValue) =>
        compareAll(x.elems, y.elems)
      case (x: MapValue, y: MapValue) =>
        compareMaps(x.entries, y.entries)
      case _ if rank(a) == UnknownRank =>
        // Only asked for or added after the tree was built
        val c = Integer.compare(a.##, b.##)
        if c != 0 then
          c
        else
          String.valueOf(a).compareTo(String.valueOf(b))
      case _ =>
        0

  // Not java.lang.Double.compare, since 0.0 equals -0.0
  private def compareDoubles(x: Double, y: Double): Int =
    if x < y then
      -1
    else if x > y then
      1
    else if x == y then
      0
    else
      java.lang.Boolean.compare(x.isNaN, y.isNaN)

  private def compareNumbers(a: Any, b: Any): Int =
    (a, b) match
      case (x: Double, y: Double) =>
        compareDoubles(x, y)
      case (x: Long, y: Long) =>
        java.lang.Long.compare(x, y)
      case _ =>
        val x = toDouble(a)
        val y = toDouble(b)
        if x.isNaN || y.isNaN || x.isInfinite || y.isInfinite then
          compareDoubles(x, y)
        else
          exact(a).compareTo(exact(b))

  // Only the infinities and NaN of Float and Double matter here
  private def toDouble(n: Any): Double =
    n match
      case d: Double =>
        d
      case f: Float =>
        f.toDouble
      case _ =>
        0.0

  private def exact(n: Any): JBigDecimal =
    n match
      case d: Double =>
        JBigDecimal(d)
      case f: Float =>
        JBigDecimal(f.toDouble)
      case i: Int =>
        JBigDecimal.valueOf(i.toLong)
      case l: Long =>
        JBigDecimal.valueOf(l)
      case s: Short =>
        JBigDecimal.valueOf(s.toLong)
      case x: Byte =>
        JBigDecimal.valueOf(x.toLong)
      case c: Char =>
        JBigDecimal.valueOf(c.toLong)
      case x: BigInt =>
        JBigDecimal(x.bigInteger)
      case x: BigDecimal =>
        x.bigDecimal
      case other =>
        throw IllegalArgumentException(s"Not a number: ${other}")

  private def compareBytes(x: Array[Byte], y: Array[Byte]): Int =
    val n = x.length.min(y.length)
    var i = 0
    while i < n && x(i) == y(i) do
      i += 1
    if i < n then
      java.lang.Byte.compare(x(i), y(i))
    else
      Integer.compare(x.length, y.length)

  private def compareAll(x: scala.collection.Seq[Any], y: scala.collection.Seq[Any]): Int =
    val xs = x.iterator
    val ys = y.iterator
    var c  = 0
    while c == 0 && xs.hasNext && ys.hasNext do
      c = content(xs.next(), ys.next())
    if c != 0 then
      c
    else
      java.lang.Boolean.compare(xs.hasNext, ys.hasNext)

  // Equal maps may hold their entries in different orders
  private def compareMaps(x: scala.collection.Map[?, ?], y: scala.collection.Map[?, ?]): Int =
    val c = Integer.compare(x.size, y.size)
    if c != 0 then
      c
    else
      val xs = sortedEntries(x)
      val ys = sortedEntries(y)
      val k  = compareAll(xs.map(_._1), ys.map(_._1))
      if k != 0 then
        k
      else
        compareAll(xs.map(_._2), ys.map(_._2))

  private def sortedEntries(m: scala.collection.Map[?, ?]): Seq[(Any, Any)] = m
    .toSeq
    .sortWith((a, b) => content(a._1, b._1) < 0)

end KeyOrdering
