package wvlet.uni.msgpack.spi

import wvlet.uni.msgpack.spi.Value.*
import wvlet.uni.test.UniTest
import wvlet.uni.util.CollisionSafeMapTest

import scala.collection.immutable.ListMap

class ValueMapTest extends UniTest:

  private def pack(entries: Seq[(Value, Value)]): Array[Byte] =
    val p = MessagePack.newPacker()
    p.packMapHeader(entries.size)
    entries.foreach { (k, v) =>
      k.writeTo(p)
      v.writeTo(p)
    }
    p.toByteArray

  private def unpack(bytes: Array[Byte]): Map[Value, Value] =
    MessagePack.newUnpacker(bytes).unpackValue match
      case m: MapValue =>
        m.entries
      case other =>
        fail(s"unexpected ${other}")

  private val max = ValueMap.MaxListMapSize

  test("maps of every size keep the entry order and equal other maps") {
    for n <- Seq(0, 1, 4, 5, max, max + 1, 1000) do
      val entries = (0 until n).map { i =>
        val key: Value =
          if i % 3 == 0 then
            LongValue(n - i)
          else
            StringValue(s"k${n - i}")
        key -> LongValue(i)
      }
      val bytes = pack(entries)
      val m     = unpack(bytes)
      m.toSeq shouldBe entries
      (m == ListMap.from(entries)) shouldBe true
      m.hashCode shouldBe ListMap.from(entries).hashCode
      pack(m.toSeq) shouldBe bytes
  }

  test("a repeated key keeps its first place and its last value") {
    for n <- Seq(3, max + 1) do
      val entries = (0 until n).map(i => StringValue(s"k${i}") -> LongValue(i))
      val m       = unpack(pack(entries :+ (StringValue("k1") -> LongValue(-1))))
      m.toSeq shouldBe entries.updated(1, StringValue("k1") -> LongValue(-1))
  }

  test("read a large map in linear time") {
    // Takes over 10 seconds when each pair of keys is compared
    val n       = 60000
    val entries = (0 until n).map(i => StringValue(s"ordinary_key_${i}") -> LongValue(i))
    unpack(pack(entries)).iterator.sameElements(entries) shouldBe true
  }

  test("read a large map whose keys share a hash code") {
    val n       = 60000
    val entries = (0 until n).map(i =>
      StringValue(CollisionSafeMapTest.colliding(i)) -> LongValue(i)
    )
    val m = unpack(pack(entries))
    m.size shouldBe n
    m.get(entries(n - 1)._1) shouldBe Some(LongValue(n - 1))
    m.get(LongValue(1)) shouldBe None
  }

end ValueMapTest
