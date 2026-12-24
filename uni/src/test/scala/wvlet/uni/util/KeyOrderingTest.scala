package wvlet.uni.util

import wvlet.uni.msgpack.spi.MessagePack
import wvlet.uni.msgpack.spi.Value
import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.codec.AnyWeaver
import wvlet.uni.weaver.codec.PrimitiveWeaver.javaSetWeaver

import java.math.BigInteger
import java.time.Instant
import java.util.UUID
import scala.collection.immutable.TreeMap
import scala.collection.immutable.TreeSet
import scala.concurrent.duration.*

class KeyOrderingTest extends UniTest:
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
    val options = (0 until 100).map(i => Option(number(i)))
    tree(CollisionSafeSet.from(options)) shouldBe false
    CollisionSafeSet.from(options).size shouldBe 100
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

end KeyOrderingTest
