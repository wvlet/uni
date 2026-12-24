package wvlet.uni.util

import wvlet.uni.msgpack.spi.Value
import wvlet.uni.msgpack.spi.Value.*

import java.math.BigDecimal as JBigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import scala.collection.mutable.ArrayBuffer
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
    * hold all the keys. Fails when neither a tree nor a hash map can hold them in reasonable time
    */
  def needsTree(size: Int, keys: => Iterator[Any]): Boolean =
    size > MaxShared && {
      val repeated = repeatedHashes(size, keys)
      repeated.nonEmpty && {
        checkScales(keys)
        if keys.forall(isKnown) then
          sharesHash(repeated, keys)
        else
          checkComparisons(repeated, keys)
          false
      }
    }

  /** The hash codes that occur more than MaxShared times, in order. Equal keys count too */
  private def repeatedHashes(size: Int, keys: Iterator[Any]): Array[Int] =
    val hashes = new Array[Int](size)
    var n      = 0
    keys.foreach { k =>
      hashes(n) = hash(k)
      n += 1
    }
    java.util.Arrays.sort(hashes)
    val repeated = Array.newBuilder[Int]
    var i        = MaxShared
    while i < n do
      // The first place where the run of one hash code is long enough
      if hashes(i) == hashes(i - MaxShared) &&
        (i == MaxShared || hashes(i - MaxShared - 1) != hashes(i))
      then
        repeated += hashes(i)
      i += 1
    repeated.result()

  /** Whether more than MaxShared different keys have one of the hash codes */
  private def sharesHash(repeated: Array[Int], keys: Iterator[Any]): Boolean =
    val distinct = Array.fill(repeated.length)(ArrayBuffer.empty[Any])
    keys.exists { k =>
      val i = java.util.Arrays.binarySearch(repeated, hash(k))
      i >= 0 && {
        val sharing = distinct(i)
        if !sharing.exists(same(_, k)) then
          sharing += k
        sharing.size > MaxShared
      }
    }

  /** Counts the comparisons that a hash map needs for keys of unknown types */
  private def checkComparisons(repeated: Array[Int], keys: Iterator[Any]): Unit =
    val distinct    = Array.fill(repeated.length)(ArrayBuffer.empty[Any])
    var comparisons = 0L
    keys.foreach { k =>
      val i = java.util.Arrays.binarySearch(repeated, hash(k))
      if i >= 0 then
        val sharing = distinct(i)
        val found   = sharing.indexWhere(same(_, k))
        if found >= 0 then
          comparisons += found + 1
        else
          comparisons += sharing.size
          sharing += k
        if comparisons > MaxComparisons then
          throw tooManyShared
    }

  /**
    * Comparing two BigDecimals of one magnitude scales one of them up, so a number with very many
    * digits is slow to compare with each of many short ones. Only numbers with one hash code are
    * compared that way
    */
  private def checkScales(keys: Iterator[Any]): Unit =
    // The hash code of each number in the upper half, then its scale from 0
    val scales = Array.newBuilder[Long]
    keys.foreach(
      foreachBigDecimal(_)(d => scales += (d.##.toLong << 32) | (d.scale.toLong - Int.MinValue))
    )
    val sorted = scales.result()
    java.util.Arrays.sort(sorted)
    var start = 0
    var i     = 0
    while i < sorted.length do
      if (sorted(i) >> 32) != (sorted(start) >> 32) then
        start = i
      val digits = sorted(i) - sorted(start)
      // Scaling takes quadratic time. A Double, since scales can differ by 2^32
      val cost = digits.toDouble * digits / MaxCheapDigits
      if digits > MaxCheapDigits && (i - start + 1) * cost > MaxComparisons then
        throw tooManyShared
      i += 1

  private def tooManyShared: IllegalArgumentException = IllegalArgumentException(
    "Too many keys share a hash code"
  )

end KeyOrdering

private[util] object KeyOrdering:
  /** The most different keys that may share a hash code in a hash map or set */
  val MaxShared = 32

  /**
    * The most comparisons of keys in a hash map or set: about 8,000 different keys with one hash
    * code
    */
  val MaxComparisons = 32 * 1024 * 1024

  /** Numbers whose scales differ by less, such as all doubles, are fast to compare */
  val MaxCheapDigits = 1000

  /** For Scala collections */
  val scalaKeys: KeyOrdering = KeyOrdering(cooperative = true)

  /** For java.util collections */
  val javaKeys: KeyOrdering = KeyOrdering(cooperative = false)

  // Values of different ranks are never equal
  private inline val UnknownRank    = -1
  private inline val SeqRank        = 7
  private inline val MapRank        = 8
  private inline val ArrayValueRank = 16
  private inline val MapValueRank   = 17
  private inline val SomeRank       = 23
  private inline val LeftRank       = 24
  private inline val RightRank      = 25
  private inline val TupleRank      = 26

  /**
    * A map key, or a part of one, as its parts: those of a map are its keys and values in the order
    * of the keys. Sorting maps while comparing them would sort the maps inside again for each
    * comparison.
    */
  private class Canonical(val rank: Int, val items: Array[Any])

  private def canonical(key: Any): Any =
    key match
      case _: String =>
        key
      case s: scala.collection.Seq[?] =>
        canonicalSeq(SeqRank, s)
      case m: scala.collection.Map[?, ?] =>
        canonicalMap(MapRank, m)
      case a: ArrayValue =>
        canonicalSeq(ArrayValueRank, a.elems)
      case m: MapValue =>
        canonicalMap(MapValueRank, m.entries)
      case Some(x) =>
        Canonical(SomeRank, Array(canonical(x)))
      case Left(x) =>
        Canonical(LeftRank, Array(canonical(x)))
      case Right(x) =>
        Canonical(RightRank, Array(canonical(x)))
      case t: Tuple =>
        canonicalSeq(TupleRank, t.productIterator)
      case _ =>
        key

  private def canonicalSeq(rank: Int, s: IterableOnce[?]): Canonical =
    val items = ArrayBuffer.empty[Any]
    val it    = s.iterator
    while it.hasNext do
      items += canonical(it.next())
    Canonical(rank, items.toArray)

  private def canonicalMap(rank: Int, m: scala.collection.Map[?, ?]): Canonical =
    val entries = ArrayBuffer.empty[(Any, Any)]
    val it      = m.iterator
    while it.hasNext do
      val (k, v) = it.next()
      entries += canonical(k) -> canonical(v)
    entries.sortInPlace()(using (a, b) => content(a._1, b._1))
    Canonical(rank, entries.iterator.flatMap((k, v) => Iterator(k, v)).toArray)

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
      case _: Byte | _: Short | _: Char | _: Int | _: Long | _: Float | _: Double | _: BigInt =>
        2
      // Equals other numbers, but no decoder mixes them
      case _: BigDecimal =>
        22
      case c: Canonical =>
        c.rank
      case _: Some[?] =>
        SomeRank
      case _: Left[?, ?] =>
        LeftRank
      case _: Right[?, ?] =>
        RightRank
      case _: Tuple =>
        TupleRank
      case _: Instant =>
        3
      case _: UUID =>
        4
      case _: FiniteDuration =>
        5
      case _: LocalDate =>
        27
      case _: LocalTime =>
        28
      case _: Duration =>
        29
      case None =>
        30
      case _: Array[?] =>
        6
      case _: scala.collection.Seq[?] =>
        SeqRank
      case _: scala.collection.Map[?, ?] =>
        MapRank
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
        ArrayValueRank
      case _: MapValue =>
        MapValueRank
      case _ =>
        UnknownRank

  /** The keys that a key is made of, if its equality is that of its parts */
  private def partsOf(key: Any): Option[Iterator[Any]] =
    key match
      case s: scala.collection.Seq[?] =>
        Some(s.iterator)
      case m: scala.collection.Map[?, ?] =>
        Some(m.iterator.flatMap((k, v) => Iterator(k, v)))
      case ArrayValue(elems) =>
        Some(elems.iterator)
      case MapValue(entries) =>
        partsOf(entries)
      case Some(x) =>
        Some(Iterator(x))
      case Left(x) =>
        Some(Iterator(x))
      case Right(x) =>
        Some(Iterator(x))
      case t: Tuple =>
        Some(t.productIterator)
      case _ =>
        None

  /** Whether `content` tells every two different keys of this kind apart */
  def isKnown(key: Any): Boolean =
    partsOf(key) match
      case Some(parts) =>
        parts.forall(isKnown)
      case None =>
        rank(key) != UnknownRank

  private def foreachBigDecimal(key: Any)(f: BigDecimal => Unit): Unit =
    key match
      case d: BigDecimal =>
        f(d)
      case _ =>
        partsOf(key) match
          case Some(parts) =>
            parts.foreach(foreachBigDecimal(_)(f))
          case None =>
            key match
              // Case classes compare their fields
              case p: Product =>
                p.productIterator.foreach(foreachBigDecimal(_)(f))
              case _ =>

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
    * apart: NaN, arrays, which are equal only to themselves, and keys that hold them. Reads no more
    * of a long key than the other key has, since a tree compares it with many short ones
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
      case (x: LocalDate, y: LocalDate) =>
        x.compareTo(y)
      case (x: LocalTime, y: LocalTime) =>
        x.compareTo(y)
      case (x: Duration, y: Duration) =>
        x.compareTo(y)
      case (x: FiniteDuration, y: FiniteDuration) =>
        x.compare(y)
      case (x: ULID, y: ULID) =>
        x.compare(y)
      case (x: BigDecimal, y: BigDecimal) =>
        // The hash code is cached, while comparing a short number with a long one scales it up
        val c = Integer.compare(x.##, y.##)
        if c != 0 then
          c
        else
          x.compare(y)
      case (x: Canonical, y: Canonical) =>
        compareAll(x.items, y.items)
      case (Some(x), Some(y)) =>
        content(x, y)
      case (Left(x), Left(y)) =>
        content(x, y)
      case (Right(x), Right(y)) =>
        content(x, y)
      case (x: Tuple, y: Tuple) =>
        compareParts(x.productIterator, y.productIterator)
      case (x: scala.collection.Seq[?], y: scala.collection.Seq[?]) =>
        compareParts(x.iterator, y.iterator)
      case (x: ArrayValue, y: ArrayValue) =>
        compareParts(x.elems.iterator, y.elems.iterator)
      case (x: scala.collection.Map[?, ?], y: scala.collection.Map[?, ?]) =>
        compareMaps(x, y)
      case (x: MapValue, y: MapValue) =>
        compareMaps(x.entries, y.entries)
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
      case (x: BigInt, y: BigInt) =>
        x.compare(y)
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

  private def compareParts(x: Iterator[Any], y: Iterator[Any]): Int =
    var c = 0
    while c == 0 && x.hasNext && y.hasNext do
      c = content(x.next(), y.next())
    if c != 0 then
      c
    else
      java.lang.Boolean.compare(x.hasNext, y.hasNext)

  private def compareMaps(x: scala.collection.Map[?, ?], y: scala.collection.Map[?, ?]): Int =
    val c = Integer.compare(x.size, y.size)
    if c != 0 then
      c
    else
      content(canonicalMap(MapRank, x), canonicalMap(MapRank, y))

  private def compareAll(x: Array[Any], y: Array[Any]): Int =
    var c = Integer.compare(x.length, y.length)
    var i = 0
    while c == 0 && i < x.length do
      c = content(x(i), y(i))
      i += 1
    c

end KeyOrdering
