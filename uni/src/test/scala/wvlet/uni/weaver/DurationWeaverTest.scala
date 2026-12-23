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
package wvlet.uni.weaver

import java.time.Duration
import wvlet.uni.surface.Surface
import wvlet.uni.test.UniTest

case class TimedJob(name: String, limit: Duration, retry: Option[Duration])

class DurationWeaverTest extends UniTest:

  private def read(s: String): Duration = Weaver.fromJson[Duration](s"\"${s}\"")

  test("pack a Duration as an ISO-8601 string") {
    val job  = TimedJob("load", Duration.ofMinutes(90), Some(Duration.ofMillis(1500)))
    val json = Weaver.of[TimedJob].toJson(job)
    json shouldBe """{"name":"load","limit":"PT1H30M","retry":"PT1.5S"}"""
    Weaver.of[TimedJob].fromJson(json) shouldBe job
    Weaver.of[TimedJob].unweave(Weaver.of[TimedJob].weave(job)) shouldBe job
  }

  test("build the same weaver from a Surface") {
    val job = TimedJob("x", Duration.ofSeconds(1), None)
    val w   = Weaver.fromSurfaceOpt(Surface.of[TimedJob]).get.asInstanceOf[Weaver[TimedJob]]
    w.unweave(Weaver.of[TimedJob].weave(job)) shouldBe job
  }

  test("read the ISO-8601 forms of a duration") {
    read("P2D") shouldBe Duration.ofDays(2)
    read("P1DT2H3M4.5S") shouldBe Duration.ofMillis(93784500)
    read("pt+5m") shouldBe Duration.ofMinutes(5)
    read("PT-0.5S") shouldBe Duration.ofMillis(-500)
    read("-PT1H-30M") shouldBe Duration.ofMinutes(-30)
    read("PT0.000000001S") shouldBe Duration.ofNanos(1)
  }

  test("any duration reads back the same") {
    forAll { (seconds: Long, nanos: Int) =>
      // Away from the ends of the range, where nanos could overflow
      val d = Duration.ofSeconds(seconds / 2, nanos.toLong)
      read(d.toString) shouldBe d
    }
    val smallest = Duration.ofSeconds(Long.MinValue)
    read(smallest.toString) shouldBe smallest
  }

  test("report a malformed duration as an error") {
    for s <- Seq(
        "",
        "P",
        "PT",
        "P1DT",
        "1H",
        "PT1",
        "PT1.5H",
        "P1W",
        "PT1.0000000001S",
        "PT9223372036854775807H"
      )
    do
      val e = intercept[Exception](read(s))
      e.getMessage shouldContain "Duration"
  }

end DurationWeaverTest
