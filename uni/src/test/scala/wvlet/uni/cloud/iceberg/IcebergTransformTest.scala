package wvlet.uni.cloud.iceberg

import wvlet.uni.test.UniTest

import java.time.Instant
import java.time.LocalDate

class IcebergTransformTest extends UniTest:
  import IcebergTransform.*

  private val Micros = 1000000L
  private val Nanos  = 1000000000L

  private def micros(iso: String): Long =
    val t = Instant.parse(iso)
    t.getEpochSecond * Micros + t.getNano / 1000

  test("match the values of the Iceberg spec") {
    val date = LocalDate.of(2017, 11, 16)
    Year.of(date, Micros) shouldBe 47
    Month.of(date, Micros) shouldBe 574
    Day.of(date, Micros) shouldBe date
    date.toEpochDay shouldBe 17486L
    val ts = micros("2017-11-16T22:31:08Z")
    Year.of(ts, Micros) shouldBe 47
    Month.of(ts, Micros) shouldBe 574
    Day.of(ts, Micros) shouldBe date
    Hour.of(ts, Micros) shouldBe 419686
    Hour.of(ts * 1000, Nanos) shouldBe 419686
    Day.of(ts * 1000, Nanos) shouldBe date
    Truncate(10).of(1, Micros) shouldBe 0
    Truncate(10).of(-1, Micros) shouldBe -10
    Truncate(10).of(1L, Micros) shouldBe 0L
    Truncate(10).of(-1L, Micros) shouldBe -10L
    Truncate(3).of("iceberg", Micros) shouldBe "ice"
  }

  test("round times before 1970 down") {
    val ts = micros("1969-12-31T23:59:59.999999Z")
    Year.of(ts, Micros) shouldBe -1
    Month.of(ts, Micros) shouldBe -1
    Day.of(ts, Micros) shouldBe LocalDate.of(1969, 12, 31)
    Hour.of(ts, Micros) shouldBe -1
    Month.of(LocalDate.of(1968, 12, 1), Micros) shouldBe -13
    Day.of(0L, Micros) shouldBe LocalDate.of(1970, 1, 1)
  }

  test("truncate strings by code point") {
    val s = "a\ud83d\ude00b\u3042"
    Truncate(2).of(s, Micros) shouldBe "a\ud83d\ude00"
    Truncate(3).of(s, Micros) shouldBe "a\ud83d\ude00b"
    Truncate(4).of(s, Micros) shouldBe s
    Truncate(2).of("", Micros) shouldBe ""
  }

  test("write partition values as iceberg-java does") {
    Year.text(47) shouldBe "2017"
    Year.text(-1) shouldBe "1969"
    Month.text(574) shouldBe "2017-11"
    Month.text(-1) shouldBe "1969-12"
    Day.text(LocalDate.of(2017, 12, 1)) shouldBe "2017-12-01"
    Hour.text(419686) shouldBe "2017-11-16-22"
    Hour.text(-1) shouldBe "1969-12-31-23"
    Truncate(2).text("ab") shouldBe "ab"
  }

  test("parse transform names") {
    Seq(Identity, Bucket(16), Truncate(4), Year, Month, Day, Hour).foreach { t =>
      IcebergTransform.parse(t.name) shouldBe Some(t)
    }
    Seq("void", "truncate[0]", "truncate[x]", "bucket[]", "days").foreach { n =>
      IcebergTransform.parse(n) shouldBe None
    }
  }

end IcebergTransformTest
