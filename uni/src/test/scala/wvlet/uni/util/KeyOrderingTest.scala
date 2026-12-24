package wvlet.uni.util

import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.msgpack.spi.Value
import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.WeaverConfig
import wvlet.uni.weaver.WeaverContext
import wvlet.uni.weaver.codec.AnyWeaver
import wvlet.uni.weaver.codec.PrimitiveWeaver.javaSetWeaver

import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import scala.collection.immutable.ListMap
import scala.collection.immutable.TreeMap
import scala.collection.immutable.TreeSet
import scala.concurrent.duration.*
import scala.util.Random

object KeyOrderingTest:
  case class Id(id: Long) derives Weaver

  case class Name(name: String):
    override def equals(that: Any): Boolean =
      that match
        case n: Name =>
          n.name.equalsIgnoreCase(name)
        case _ =>
          false

    override def hashCode: Int = 1

  class NoHash(a: Int, val b: Int):
    override def equals(that: Any): Boolean =
      that match
        case p: NoHash =>
          p.b == b
        case _ =>
          false

class KeyOrderingTest extends UniTest:
  import KeyOrderingTest.*
  import CollisionSafeMapTest.colliding

  // Takes over 10 seconds when each pair of keys is compared
  private val many = 30000

  /** Distinct numbers with one hash code */
  private def number(i: Int): Long = (i.toLong << 32) | i

  /** Negative ones, since MessagePack holds a large positive number as an unsigned one */
  private def negative(i: Int): Long = Long.MinValue | number(i)

  /** Unsigned 64-bit numbers with one hash code; i is below 32768 */
  private def unsigned(i: Int): BigInteger =
    if isScalaJVM then
      BigInteger.valueOf((i.toLong << 32) | (0x200000 - 31 * i))
    else
      BigInteger.valueOf(((0x200000 - 33 * i).toLong << 32) | i)

  private def bytes(i: Int): Array[Byte] = colliding(i).getBytes("UTF-8")

  private def words(n: Int): Seq[String] = (0 until n).map(colliding)

  private def strings(n: Int): String = words(n).map(s => s"\"${s}\"").mkString("[", ",", "]")

  /** Many colliding keys of one kind, so that a tree is needed */
  private val families: Seq[(String, Int => Any)] = Seq(
    "String"          -> colliding,
    "Long"            -> number,
    "BigInt"          -> (i => BigInt(number(i))),
    "BigDecimal"      -> (i => BigDecimal(number(i))),
    "UUID"            -> (i => UUID(i, i)),
    "FiniteDuration"  -> (i => (i.toLong << 32).nanos),
    "Seq"             -> (i => Seq(number(i), "a")),
    "Map"             -> (i => Map(number(i) -> 1L)),
    "Some"            -> (i => Some(number(i))),
    "Left"            -> (i => Left(number(i))),
    "Right"           -> (i => Right(colliding(i))),
    "Tuple1"          -> (i => Tuple1(number(i))),
    "Tuple2"          -> (i => (number(i), "a")),
    "Tuple3"          -> (i => ("a", Some(number(i)), Seq(1))),
    "Tuple of 23"     -> (i => Tuple.fromArray(Array.fill[Any](23)(number(i)))),
    "LocalTime"       -> (i => LocalTime.ofNanoOfDay(number(i))),
    "Duration"        -> (i => Duration.ofSeconds(number(i))),
    "LongValue"       -> (i => LongValue(number(i))),
    "BigIntegerValue" -> (i => BigIntegerValue(unsigned(i))),
    "StringValue"     -> (i => StringValue(colliding(i))),
    "BinaryValue"     -> (i => BinaryValue(bytes(i))),
    "ExtensionValue"  -> (i => ExtensionValue(5, bytes(i))),
    "ArrayValue"      -> (i => ArrayValue(IndexedSeq(LongValue(number(i))))),
    "MapValue"        -> (i => MapValue(Map(LongValue(number(i)) -> NilValue)))
  )

  /** Keys that are easy to take for one another. The arrays and NaN are equal only to themselves */
  private val lookalikes: Seq[Any] = Seq(
    null,
    true,
    false,
    0,
    0L,
    0.0,
    -0.0,
    1,
    1L,
    1.0,
    1.0f,
    1.5,
    0.1,
    0.1f,
    BigInt(1),
    BigInt(2).pow(80),
    Long.MaxValue,
    Long.MaxValue - 1,
    Double.PositiveInfinity,
    Double.NegativeInfinity,
    Double.NaN,
    "",
    "1",
    "null",
    "[1,2]",
    Array[Byte](1, 2),
    Array[Byte](1, 2),
    Seq(1L, 2L),
    List(1, 2),
    Vector(1L),
    Map("a" -> 1L, "b" -> 2L),
    Map("b" -> 2L, "a" -> 1L),
    Map("a" -> 2L, "b" -> 1L),
    None,
    Some(1),
    Some(1L),
    Some(Some(1)),
    Some(None),
    Some(null),
    Some(Double.NaN),
    Left(1),
    Right(1),
    Right(1.0),
    Tuple1(1),
    Tuple1(Seq(1)),
    EmptyTuple,
    (1, 2),
    (1L, 2.0),
    (2, 1),
    (1, 2, 3),
    (1, (2, 3)),
    ((1, 2), 3),
    Tuple.fromArray(Array.tabulate[Any](23)(identity)),
    Tuple.fromArray(Array.tabulate[Any](23)(_.toLong)),
    Tuple.fromArray(Array.tabulate[Any](24)(identity)),
    LocalDate.of(2026, 12, 24),
    LocalDate.of(2026, 12, 25),
    LocalTime.of(1, 2),
    LocalTime.of(1, 3),
    Duration.ofSeconds(1),
    Duration.ofMillis(1000),
    Duration.ofMillis(1001),
    Instant.ofEpochSecond(1),
    Instant.ofEpochSecond(1).toString,
    NilValue,
    BooleanValue(true),
    LongValue(1),
    BigIntegerValue(BigInteger.ONE),
    DoubleValue(1.0),
    DoubleValue(0.0),
    DoubleValue(-0.0),
    DoubleValue(Double.NaN),
    StringValue("1"),
    StringValue("AQI="),
    BinaryValue(Array(1, 2)),
    BinaryValue(Array(1, 2)),
    BinaryValue(Array(1, 2, 3)),
    ExtensionValue(1, Array(1, 2)),
    ExtensionValue(2, Array(1, 2)),
    ArrayValue(IndexedSeq(LongValue(1), StringValue("AQI="))),
    TimestampValue(Instant.ofEpochSecond(1)),
    StringValue(Instant.ofEpochSecond(1).toString),
    MapValue(Map(LongValue(1) -> NilValue, LongValue(2) -> NilValue)),
    MapValue(Map(LongValue(2) -> NilValue, LongValue(1) -> NilValue))
  )

  test("only equal keys compare as 0") {
    for
      a <- lookalikes
      b <- lookalikes
    do
      if (KeyOrdering.scalaKeys.compare(a, b) == 0) != (a == b) then
        fail(s"Scala: ${a} and ${b}")
      // BigInt(1) equals 1, but 1 doesn't equal BigInt(1)
      val javaEqual = java.util.Objects.equals(a, b) && java.util.Objects.equals(b, a)
      if (KeyOrdering.javaKeys.compare(a, b) == 0) != javaEqual then
        fail(s"Java: ${a} and ${b}")
  }

  test("the order is antisymmetric and transitive") {
    val keys = lookalikes ++ families.flatMap((_, key) => (0 until 3).map(key))
    for order <- Seq(KeyOrdering.scalaKeys, KeyOrdering.javaKeys) do
      val c = keys.map(a => keys.map(b => order.compare(a, b).sign).toArray).toArray
      for
        i <- keys.indices
        j <- keys.indices
      do
        if i != j && c(i)(j) != -c(j)(i) then
          fail(s"${keys(i)} and ${keys(j)} have no order")
        for k <- keys.indices do
          if c(i)(j) <= 0 && c(j)(k) <= 0 && c(i)(k) > 0 then
            fail(s"${keys(i)}, ${keys(j)}, ${keys(k)} have no order")
  }

  test("trees hold the same keys as hash maps and sets") {
    for (name, key) <- families do
      debug(name)
      // Every key twice, as two objects
      val entries = (0 until 200).map(i => key(i % 100) -> i)
      entries.map(_._1.##).distinct.size shouldBe 1
      val m = CollisionSafeMap.from(entries)
      m.isInstanceOf[TreeMap[?, ?]] shouldBe true
      (m == entries.toMap) shouldBe true
      (entries.toMap == m) shouldBe true
      (0 until 100).forall(i => m.get(key(i)).contains(i + 100)) shouldBe true
      m.get(key(100)) shouldBe None

      val keys = entries.map(_._1)
      val s    = CollisionSafeSet.from(keys)
      s.isInstanceOf[TreeSet[?]] shouldBe true
      (s == keys.toSet) shouldBe true
      (keys.toSet == s) shouldBe true

      val jm = CollisionSafeMap.mutableJavaMap(entries)
      jm.size shouldBe 100
      jm.get(key(3)) shouldBe 103
      val js = CollisionSafeSet.mutableJavaSet(keys)
      js.size shouldBe 100
      js.contains(key(99)) shouldBe true
      js.contains(key(100)) shouldBe false
  }

  test("lookalike keys stay apart in a tree") {
    val keys = (0 until 100).map(number) ++ lookalikes
    val m    = CollisionSafeMap.from[Any, Int](keys.map(_ -> 1))
    m.isInstanceOf[TreeMap[?, ?]] shouldBe true
    m.size shouldBe keys.toSet.size
    CollisionSafeSet.from[Any](keys).size shouldBe keys.toSet.size
    val javaKeys = keys.filterNot(_.isInstanceOf[BigInt])
    CollisionSafeSet.mutableJavaSet[Any](javaKeys).size shouldBe
      java.util.HashSet[Any](java.util.Arrays.asList(javaKeys*)).size
  }

  test("repeated elements and other types stay in a hash set") {
    def tree(s: Set[?]): Boolean = s.isInstanceOf[TreeSet[?]]
    tree(CollisionSafeSet.from(Seq.fill(1000)("a"))) shouldBe false
    tree(CollisionSafeSet.from((0 until KeyOrdering.MaxShared).map(number))) shouldBe false
    tree(CollisionSafeSet.from((0 to KeyOrdering.MaxShared).map(number))) shouldBe true
    // Nothing is known about the equality of these
    val ids = (0 until 100).map(i => Id(number(i)))
    for keys <- Seq[Seq[Any]](ids, ids.map(Some(_)), ids.map(_ -> 1), number(1) +: ids) do
      tree(CollisionSafeSet.from(keys)) shouldBe false
      CollisionSafeSet.from(keys).size shouldBe keys.size
  }

  test("a class keeps its own equality") {
    val names = (0 until 200).map(i =>
      Name(
        if i < 100 then
          s"n${i}"
        else
          s"N${i - 100}"
      )
    )
    CollisionSafeSet.from(names).size shouldBe 100
    CollisionSafeSet.from(names.map(Some(_))).size shouldBe 100
    CollisionSafeMap.listMap(names.map(_ -> 1)).size shouldBe 100
    // == without a matching hash code: only a ListMap merges these
    val broken = (0 until 100).map(i => NoHash(i, i % 10) -> i)
    CollisionSafeMap.listMap(broken).toSeq shouldBe ListMap.from(broken).toSeq
  }

  test("refuse too many colliding keys of an unknown type") {
    val allowed = (0 until 2000).map(i => Id(number(i)))
    CollisionSafeSet.from(allowed).size shouldBe 2000
    val tooMany = (0 until 8300).map(i => Id(number(i)))
    for build <- Seq[() => Any](
        () => CollisionSafeSet.from(tooMany),
        () => CollisionSafeMap.ordered(tooMany.map(Some(_) -> 1)),
        () => CollisionSafeMap.mutableJavaMap(tooMany.map(_ -> 1))
      )
    do
      intercept[IllegalArgumentException](build()).getMessage shouldContain "share a hash code"
    // Many keys are fine when they don't collide, or are the same key
    CollisionSafeSet.from((0 until 50000).map(i => Id(i))).size shouldBe 50000
    CollisionSafeSet.from((0 until 50000).map(i => Id(number(i % 100)))).size shouldBe 100
  }

  test("a list map keeps the order and the last values") {
    for (name, key) <- families do
      debug(name)
      val entries = Random(1).shuffle((0 until 200).map(i => key(i % 100) -> i))
      val m       = CollisionSafeMap.listMap(entries)
      m.toSeq shouldBe ListMap.from(entries).toSeq
      m.get(key(3)) shouldBe ListMap.from(entries).get(key(3))
    for n <- Seq(0, 1, 100, 101, 1000) do
      val entries = (0 until n).map(i => s"k${(i * 7) % 900}" -> i)
      CollisionSafeMap.listMap(entries).toSeq shouldBe ListMap.from(entries).toSeq
  }

  test("weavers read options, tuples, and list maps in linear time") {
    val pairs = (0 until many).map(i => s"[${number(i)},1]").mkString("[", ",", "]")
    summon[Weaver[Set[(Long, Int)]]].fromJson(pairs).size shouldBe many
    val numbers = (0 until many).map(number).mkString("[", ",", "]")
    summon[Weaver[Set[Option[Long]]]].fromJson(numbers).contains(Some(number(7))) shouldBe true
    for key <- Seq[Int => String](colliding, i => s"k${i}") do
      val json = (0 until many).map(i => s"\"${key(i)}\":${i}").mkString("{", ",", "}")
      val m    = summon[Weaver[ListMap[String, Int]]].fromJson(json)
      m.size shouldBe many
      m.head shouldBe (key(0)        -> 0)
      m.last shouldBe (key(many - 1) -> (many - 1))
  }

  test("weavers read sets of colliding elements in linear time") {
    val s = strings(many)
    summon[Weaver[Set[String]]].fromJson(s).contains(colliding(many - 1)) shouldBe true
    summon[Weaver[java.util.Set[String]]].fromJson(s).contains(colliding(9)) shouldBe true
    Weaver.fromSurface(Surface.of[Set[String]]).fromJson(s) shouldMatch { case x: Set[?] =>
      x.size shouldBe many
    }
    Weaver.fromSurface(Surface.of[java.util.Set[String]]).fromJson(s) shouldMatch {
      case x: java.util.Set[?] =>
        x.size shouldBe many
    }
    val numbers = (0 until many).map(number).mkString("[", ",", "]")
    summon[Weaver[Set[Long]]].fromJson(numbers).size shouldBe many
  }

  test("read MessagePack maps of colliding keys in linear time") {
    val keys: Seq[Int => Value] = Seq(
      i => LongValue(negative(i)),
      i => BigIntegerValue(unsigned(i)),
      i => BinaryValue(bytes(i)),
      i => ExtensionValue(5, bytes(i))
    )
    for key <- keys do
      val p = MessagePack.newPacker()
      p.packMapHeader(many)
      for i <- 0 until many do
        key(i).writeTo(p)
        p.packInt(i)
      val msgpack = p.toByteArray
      MessagePack.newUnpacker(msgpack).unpackValue shouldMatch { case m: MapValue =>
        m.size shouldBe many
        m.get(key(many - 1)) shouldBe Some(LongValue(many - 1))
      }
      AnyWeaver.default.unweave(msgpack) shouldMatch { case m: Map[?, ?] =>
        m.size shouldBe many
      }
  }

  /** MessagePack maps of one entry count, and so of one hash code pattern, as keys of a tree */
  private def collidingPairs(first: Int => Value): Seq[(Value, Int)] = (0 until 100).map(i =>
    ArrayValue(IndexedSeq(first(i), StringValue(colliding(i)))) -> i
  )

  private def mapOf(keys: Value*): MapValue = MapValue(keys.map(_ -> NilValue).toMap)

  test("compare maps nested in map keys without sorting them again at each level") {
    val l = mapOf(
      mapOf(StringValue("s"), StringValue("t")),
      mapOf(StringValue("s"), StringValue("u"))
    )
    def key = (1 to 60).foldLeft(mapOf(NilValue, BooleanValue(true)))((x, _) => mapOf(x, l))
    val m   = CollisionSafeMap.from(collidingPairs(_ => key))
    m.isInstanceOf[TreeMap[?, ?]] shouldBe true
    m.size shouldBe 100
    m.get(ArrayValue(IndexedSeq(key, StringValue(colliding(5))))) shouldBe Some(5)
  }

  test("compare deeply nested keys") {
    def arrays = (1 to 300).foldLeft[Value](NilValue)((x, _) => ArrayValue(IndexedSeq(x)))
    def maps   = (1 to 300).foldLeft[Value](NilValue)((x, _) => MapValue(Map(LongValue(1) -> x)))
    CollisionSafeMap.from(collidingPairs(_ => arrays)).size shouldBe 100
    CollisionSafeMap.from(collidingPairs(_ => maps)).size shouldBe 100
  }

  test("look for collisions in linear time") {
    // The repeated 0 starts the search, and mutable.HashMap puts the others into one bucket
    val n = 32000
    val s = Seq.fill(KeyOrdering.MaxShared + 1)(0) ++ (1 to n).map(_ * 65537)
    CollisionSafeSet.from(s).size shouldBe n + 1
  }

  test("order a long decimal number among short ones") {
    val long  = BigDecimal(s"1.${"0" * 100000}1")
    val short = (20000 until 0 by -1).map(i => BigDecimal(s"1.${100000 + i}"))
    val s = CollisionSafeSet.from((0 until 100).map(i => BigDecimal(number(i))) ++ (long +: short))
    s.isInstanceOf[TreeSet[?]] shouldBe true
    s.size shouldBe 20101
  }

  test("refuse long BigDecimals among many short ones with the same hash code") {
    val long = BigDecimal("1." + "0" * 5000)
    long.## shouldBe BigDecimal(1).##
    CollisionSafeSet.from(long +: Seq.fill(100)(BigDecimal(1))).size shouldBe 1
    val many = long +: Seq.fill(10000)(BigDecimal(1))
    for keys <- Seq[Seq[Any]](many, many.map(Some(_)), many.map(_ -> 1)) do
      intercept[IllegalArgumentException](CollisionSafeSet.from(keys))
    // As many numbers of the same length are fine
    CollisionSafeSet.from(Seq.fill(10000)(long)).size shouldBe 1
  }

  test("one long key does not slow down the others") {
    val same = (0 until 100).map(i => (number(i), Seq.empty[Int]))
    // The long key stays near the root of the tree
    val long  = (0L, Seq.range(0, 200000))
    val short = (1 to 10000).flatMap(i => Seq((i.toLong, Seq.empty[Int]), (-i.toLong, Seq(1))))
    val keys  = long +: (same ++ short)
    val s     = CollisionSafeSet.from(keys)
    s.isInstanceOf[TreeSet[?]] shouldBe true
    s.size shouldBe keys.distinct.size
    s.contains(long) shouldBe true
  }

  test("refuse a long BigDecimal inside a key with its own hash code") {
    val long = BigDecimal("1." + "0" * 5000)
    val same = (0 until 100).map(i => (BigDecimal(2), number(i)))
    val keys = same ++ ((long, 0L) +: (1 to 10000).map(i => (BigDecimal(1), i.toLong)))
    intercept[IllegalArgumentException](CollisionSafeSet.from(keys))
  }

  test("accept ordinary BigDecimals of different scales") {
    val extremes = (BigDecimal(Double.MaxValue), BigDecimal(Double.MinPositiveValue))
    CollisionSafeSet.from(Seq.fill(60000)(extremes)).size shouldBe 1
    val zeros = (0 until 2000000).map(i => BigDecimal(java.math.BigDecimal.valueOf(0, i % 2 * 18)))
    CollisionSafeSet.from(zeros).size shouldBe 1
    val negative = Seq.fill(40000)(BigDecimal("1E+3")) ++ Seq.fill(40000)(BigDecimal("1000"))
    CollisionSafeSet.from(negative).size shouldBe 1
  }

  test("a list map of keys that differ only in the upper bits") {
    val keys = (0 until 30000).map(i => (i << 16) | i)
    CollisionSafeMap.listMap(keys.map(k => k -> k)).size shouldBe keys.size
    // The first of two equal keys stays
    val mixed = (0 until 100).map(i => (i: Any) -> 0) ++
      (0 until 100).map(i => (i.toLong: Any) -> 1)
    val m = CollisionSafeMap.listMap(mixed)
    m.keys.forall(_.isInstanceOf[Int]) shouldBe true
    m.values.toSet shouldBe Set(1)
  }

  test("weavers report too many colliding keys as a decode error") {
    val tooMany = (0 until 8300).map(i => Id(number(i)))
    val ids     = summon[Weaver[Seq[Id]]].weave(tooMany)
    for weaver <- Seq[Weaver[?]](summon[Weaver[Set[Id]]], Weaver.fromSurface(Surface.of[Set[Id]]))
    do
      val context = WeaverContext(WeaverConfig())
      weaver.unpack(MessagePack.newUnpacker(ids), context)
      context.getError.map(_.getMessage).getOrElse("") shouldContain "share a hash code"
  }

end KeyOrderingTest
