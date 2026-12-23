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
package wvlet.uni.text.cron

import java.time.Instant
import wvlet.uni.test.UniTest
import wvlet.uni.test.check.Gen

class CronPropertyTest extends UniTest:

  // A field as text, and the values that it selects
  private def field(min: Int, max: Int): Gen[(String, Set[Int])] =
    val value = Gen.chooseNum(min, max)
    Gen.frequency(
      2 -> Gen.const(("*", (min to max).toSet)),
      2 -> Gen.nonEmptyListOf(value).map(vs => (vs.mkString(","), vs.toSet)),
      1 ->
        value
          .zip(value)
          .map { (a, b) =>
            val (from, to) = (a.min(b), a.max(b))
            (s"${from}-${to}", (from to to).toSet)
          },
      1 -> Gen.chooseNum(1, max - min).map(n => (s"*/${n}", (min to max by n).toSet))
    )

  // Within 1970 to 2100
  private val time: Gen[Long] = Gen.chooseNum(0L, 4_102_444_800L)

  private def firesAt(t: Long, minutes: Set[Int], hours: Set[Int]): Boolean =
    t % 60 == 0 && minutes.contains((t / 60 % 60).toInt) && hours.contains((t / 3600 % 24).toInt)

  test("next is the first matching minute after the given time") {
    forAll(field(0, 59), field(0, 23), time) { (minute, hour, after) =>
      val cron = Cron.parse(s"${minute._1} ${hour._1} * * *")
      // Every schedule without a day fires within the next 24 hours
      val expected = Iterator
        .iterate((after / 60 + 1) * 60)(_ + 60)
        .take(24 * 60)
        .find(firesAt(_, minute._2, hour._2))
      Some(cron.next(Instant.ofEpochSecond(after)).getEpochSecond) shouldBe expected
    }
  }

  test("matches agrees with next for any fields") {
    val day   = field(1, 28).map(_._1)
    val month = field(1, 12).map(_._1)
    val week  = field(0, 6).map(_._1)
    forAll(day, month, week, time) { (d, m, w, after) =>
      val cron = Cron.parse(s"0 0 ${d} ${m} ${w}")
      val next = cron.next(Instant.ofEpochSecond(after)).getEpochSecond
      cron.matches(Instant.ofEpochSecond(next)) shouldBe true
      // No midnight between the two matches. Limited to a year
      Iterator
        .iterate((after / 86400 + 1) * 86400)(_ + 86400)
        .take(366)
        .takeWhile(_ < next)
        .exists(t => cron.matches(Instant.ofEpochSecond(t))) shouldBe false
    }
  }

end CronPropertyTest
