/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.http

import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

/**
  * Compare [[HttpMultiMap]] with a simple list of (first spelling, values)
  */
class HttpMultiMapPropertyTest extends UniTest:

  private type Model = Vector[(String, Vector[String])]

  private enum Op:
    case Add(key: String, value: String)
    case Set(key: String, value: String)
    case Remove(key: String)
    case Concat(entries: List[(String, String)])

  // Enough keys to pass the size that adds a hash index, in several spellings
  private val key: Gen[String] =
    for
      i     <- Gen.chooseNum(0, HttpMultiMap.IndexThreshold * 2)
      upper <- Gen.oneOf(true, false)
    yield
      if upper then
        s"X-Key${i}"
      else
        s"x-key${i}"

  private val value: Gen[String] = Gen.chooseNum(0, 9).map(_.toString)

  private val op: Gen[Op] = Gen.frequency(
    6 -> key.zip(value).map(Op.Add(_, _)),
    2 -> key.zip(value).map(Op.Set(_, _)),
    2 -> key.map(Op.Remove(_)),
    1 -> Gen.listOfN(5, key.zip(value)).map(Op.Concat(_))
  )

  private def indexOf(m: Model, key: String): Int = m.indexWhere(_._1.equalsIgnoreCase(key))

  private def add(m: Model, key: String, value: String): Model =
    indexOf(m, key) match
      case -1 =>
        m :+ (key -> Vector(value))
      case i =>
        m.updated(i, m(i)._1 -> (m(i)._2 :+ value))

  private def run(m: Model, op: Op): Model =
    op match
      case Op.Add(k, v) =>
        add(m, k, v)
      case Op.Set(k, v) =>
        indexOf(m, k) match
          case -1 =>
            m :+ (k -> Vector(v))
          case i =>
            m.updated(i, m(i)._1 -> Vector(v))
      case Op.Remove(k) =>
        m.filterNot(_._1.equalsIgnoreCase(k))
      case Op.Concat(entries) =>
        // The entries of the other map are grouped by key first
        entries
          .foldLeft(Vector.empty: Model)((o, e) => add(o, e._1, e._2))
          .flatMap((k, vs) => vs.map(k -> _))
          .foldLeft(m)((o, e) => add(o, e._1, e._2))

  private def run(m: HttpMultiMap, op: Op): HttpMultiMap =
    op match
      case Op.Add(k, v) =>
        m.add(k, v)
      case Op.Set(k, v) =>
        m.set(k, v)
      case Op.Remove(k) =>
        m.remove(k)
      case Op.Concat(entries) =>
        m ++ HttpMultiMap.fromSeq(entries)

  test("any sequence of operations gives the same entries and lookups as a simple list") {
    forAll(Gen.listOfN(80, op)) { ops =>
      var map   = HttpMultiMap.empty
      var model = Vector.empty: Model
      ops.foreach { op =>
        val before        = map
        val beforeEntries = map.entries
        map = run(map, op)
        model = run(model, op)
        map.size shouldBe model.size
        map.entries shouldBe model.flatMap((k, vs) => vs.map(k -> _))
        // The map is immutable
        before.entries shouldBe beforeEntries
      }
      for i <- 0 to HttpMultiMap.IndexThreshold * 2 do
        val expected = model.find(_._1.equalsIgnoreCase(s"X-KEY${i}")).map(_._2)
        map.getAll(s"X-KEY${i}") shouldBe expected.getOrElse(Vector.empty)
        map.get(s"X-KEY${i}") shouldBe expected.map(_.head)
        map.contains(s"X-KEY${i}") shouldBe expected.isDefined
    }
  }

end HttpMultiMapPropertyTest
