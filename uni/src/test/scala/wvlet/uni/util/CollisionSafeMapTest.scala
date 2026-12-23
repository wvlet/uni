package wvlet.uni.util

import wvlet.uni.json.JSON
import wvlet.uni.json.JSONValueOps
import wvlet.uni.json.JSONValueSeqOps
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver
import wvlet.uni.weaver.codec.AnyWeaver
import wvlet.uni.weaver.codec.PrimitiveWeaver.javaMapWeaver

import scala.collection.immutable.TreeMap
import scala.collection.immutable.VectorMap

object CollisionSafeMapTest:
  /** Distinct names with one hash code; i is below 65536 */
  def colliding(i: Int): String = (15 to 0 by -1)
    .map(b =>
      if ((i >>> b) & 1) == 0 then
        "Aa"
      else
        "BB"
    )
    .mkString

class CollisionSafeMapTest extends UniTest:
  import CollisionSafeMapTest.colliding

  // Takes over 10 seconds on every platform when each pair of names is compared
  private val many = 30000

  private def json(n: Int): String = (0 until n)
    .map(i => s"\"${colliding(i)}\":${i}")
    .mkString("{", ",", "}")

  test("names share a hash code") {
    (0 until 100).map(colliding(_).hashCode).distinct.size shouldBe 1
    (0 until 100).map(colliding).distinct.size shouldBe 100
  }

  test("use a TreeMap only when many string keys share a hash code") {
    def tree(m: Map[?, ?]): Boolean = m.isInstanceOf[TreeMap[?, ?]]
    val max                         = CollisionSafeMap.MaxShared
    tree(CollisionSafeMap.from((0 until max).map(i => colliding(i) -> i))) shouldBe false
    tree(CollisionSafeMap.from((0 to max).map(i => colliding(i) -> i))) shouldBe true
    tree(CollisionSafeMap.from((0 until 1000).map(i => s"k${i}" -> i))) shouldBe false
    tree(CollisionSafeMap.from((0 until 1000).map(i => i -> i))) shouldBe false
    // Found among other names
    val mixed = (0 until 500).map(i => s"k${i}" -> i) ++ (0 to max).map(i => colliding(i) -> i)
    tree(CollisionSafeMap.from(mixed)) shouldBe true
    // One key of another type doesn't turn the check off
    val any = CollisionSafeMap.from[Any, Int]((1L -> -1) +: mixed)
    tree(any) shouldBe true
    any.get(1L) shouldBe Some(-1)
  }

  test("keep the order of entries that don't collide") {
    val entries = (0 until 100).map(i => s"k${99 - i}" -> i)
    val m       = CollisionSafeMap.ordered(entries)
    m shouldMatch { case _: VectorMap[?, ?] =>
    }
    m.toSeq shouldBe entries
  }

  test("a map of colliding names behaves as a hash map") {
    val entries = (0 until 100).map(i => colliding(i) -> i)
    val m       = CollisionSafeMap.from(entries :+ (colliding(0) -> -1))
    val hashMap = entries.toMap.updated(colliding(0), -1)
    (m == hashMap) shouldBe true
    (hashMap == m) shouldBe true
    m.hashCode shouldBe hashMap.hashCode
    m.get("absent") shouldBe None
  }

  test("take keys of other types later") {
    val m = CollisionSafeMap.from[Any, Int]((0 until 100).map(i => colliding(i) -> i))
    m.get(5) shouldBe None
    val more = m.updated(5, 1).updated(6L, 2).updated(null, 3)
    more.size shouldBe 103
    more.get(5) shouldBe Some(1)
    more.get(6) shouldBe Some(2)
    more.get(null) shouldBe Some(3)
    more.get(colliding(7)) shouldBe Some(7)
  }

  test("JSON objects of colliding names become maps in linear time") {
    val s = json(many)
    val v = JSON.parse(s)
    v.getValue.asInstanceOf[Map[String, Any]](colliding(many - 1)) shouldBe many - 1
    v.toObjectValue.size shouldBe many
    Seq(v).toObjectValue.size shouldBe many
  }

  test("weavers read maps of colliding names in linear time") {
    val s = json(many)
    AnyWeaver.default.fromJson(s).asInstanceOf[Map[?, ?]].size shouldBe many
    summon[Weaver[Map[String, Int]]].fromJson(s).get(colliding(9)) shouldBe Some(9)
    summon[Weaver[java.util.Map[String, Int]]].fromJson(s).get(colliding(9)) shouldBe 9
    // The weaver of a map found through its Surface
    Weaver.fromSurface(Surface.of[Map[String, Int]]).fromJson(s) shouldMatch { case m: Map[?, ?] =>
      m.size shouldBe many
    }
    Weaver.fromSurface(Surface.of[java.util.Map[String, Int]]).fromJson(s) shouldMatch {
      case m: java.util.Map[?, ?] =>
        m.size shouldBe many
    }
  }

end CollisionSafeMapTest
