package wvlet.uni.util

import wvlet.uni.cloud.parquet.Parquet
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetFilter
import wvlet.uni.cloud.parquet.ParquetReadOptions
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.json.IntegerOverflow
import wvlet.uni.json.JSON
import wvlet.uni.json.TooManyDigits
import wvlet.uni.test.UniTest
import wvlet.uni.weaver.Weaver

import java.io.ByteArrayOutputStream

object BigNumberTextTest:
  case class Price(amount: BigDecimal) derives Weaver
  case class Holder(price: Option[Price]) derives Weaver
  case class Count(n: Option[BigInt]) derives Weaver

class BigNumberTextTest extends UniTest:
  import BigNumberTextTest.*

  private val limit = BigNumberText.MaxDigits

  private def refused(body: => Any): Unit =
    val e = intercept[NumberFormatException](body)
    e.getMessage shouldContain "Too many digits"
    e.getMessage shouldContain "10000"

  test("the limit is 10,000 digits") {
    limit shouldBe 10000
  }

  test("accept 10,000 digits and refuse 10,001") {
    val nines = "9" * limit
    BigNumberText.toBigDecimal(nines).precision shouldBe limit
    BigNumberText.toBigInt(nines).toString shouldBe nines
    refused(BigNumberText.toBigDecimal(nines + "9"))
    refused(BigNumberText.toBigInt(nines + "9"))
  }

  test("a sign, a decimal point, and an exponent are not digits") {
    val half = "7" * (limit / 2)
    for text <- Seq(
        s"-${half}.${half}E-123",
        s"+${half}.${half}e+123",
        s"${half}${half}.",
        s".${half}${half}"
      )
    do
      BigNumberText.toBigDecimal(text) shouldBe BigDecimal(text)
    for text <- Seq(
        s"-${half}.${half}7E-123",
        s"+7${half}.${half}e123",
        s"${half}${half}7.",
        s".${half}${half}7"
      )
    do
      refused(BigNumberText.toBigDecimal(text))
    BigNumberText.toBigInt(s"-${half}${half}") shouldBe BigInt(s"-${half}${half}")
    refused(BigNumberText.toBigInt(s"-${half}${half}7"))
  }

  test("zeros count as digits at both ends") {
    BigNumberText.toBigDecimal("0" * (limit - 1) + "1") shouldBe BigDecimal(1)
    refused(BigNumberText.toBigDecimal("0" * limit + "1"))
    refused(BigNumberText.toBigInt("0" * limit + "1"))
    refused(BigNumberText.toBigDecimal("0." + "0" * limit))
  }

  test("malformed text fails as before, and quickly when it is long") {
    for text <- Seq("", "-", ".", "1e", "abc", "1.2.3", "e5") do
      intercept[NumberFormatException](BigNumberText.toBigDecimal(text))
      intercept[NumberFormatException](BigNumberText.toBigInt(text))
    for text <- Seq("." * 1000000, "7" * 1000000 + "x", "-" * 1000000) do
      refused(BigNumberText.toBigDecimal(text))
    // Not digits, so the exponent is read as usual
    intercept[NumberFormatException](BigNumberText.toBigDecimal("1e" + "7" * 20000))
  }

  test("refuse a million digits in decoded values") {
    val long = "7" * 1000000
    val q    = s"\"${long}\""
    refused(Weaver.fromJson[BigDecimal](q))
    refused(Weaver.fromJson[BigInt](q))
    refused(Weaver.unweave[BigDecimal](Weaver.weave[String](long)))
    refused(Weaver.fromJson[Map[BigDecimal, Int]](s"{${q}:1}"))
    refused(Weaver.fromJson[Map[BigInt, Int]](s"{${q}:1}"))
    refused(Weaver.fromJson[Seq[BigDecimal]](s"[1,${q}]"))
    intercept[IllegalArgumentException](Weaver.fromJson[Price](s"{\"amount\":${q}}"))
    intercept[IllegalArgumentException](Weaver.fromJson[Holder](s"{\"price\":{\"amount\":${q}}}"))
    intercept[IllegalArgumentException](Weaver.fromJson[Count](s"{\"n\":${q}}"))
  }

  test("a JSON integer beyond the limit is a parse error") {
    val nines = "9" * limit
    intercept[IntegerOverflow](JSON.parse(s"[${nines}]"))
    intercept[TooManyDigits](JSON.parse(s"[${nines}9]")).getMessage shouldContain "Too many digits"
    intercept[TooManyDigits](JSON.parse(s"{\"a\":-${"7" * 1000000}}"))
    // Read as a double, in linear time
    JSON.parse(s"[0.${nines}9]") shouldBe JSON.JSONArray(IndexedSeq(JSON.JSONDouble(1.0)))
  }

  test("case class keys with one long number among many short ones") {
    val long = Price(BigDecimal("1." + "0" * (limit - 1)))
    val few  = long +: Seq.fill(100)(Price(BigDecimal(1)))
    CollisionSafeSet.from(few).size shouldBe 1
    val many = long +: Seq.fill(1000)(Price(BigDecimal(1)))
    for keys <- Seq[Seq[Any]](many, many.map(p => Holder(Some(p)))) do
      intercept[IllegalArgumentException](CollisionSafeSet.from(keys))
      intercept[IllegalArgumentException](CollisionSafeMap.from(keys.map(_ -> 1)))
    CollisionSafeSet.from(Seq.fill(60000)(Price(BigDecimal(1)))).size shouldBe 1
  }

  private val decimals = ParquetSchema.builder("t").optional("d", ParquetType.decimal(9, 2)).build()

  private def write(d: String): Array[Byte] =
    val out = ByteArrayOutputStream()
    val w   = Parquet.newRecordWriter(out, decimals)
    w.write(Map("d" -> d))
    w.close()
    out.toByteArray

  test("text written to a DECIMAL column") {
    def error(d: String): String = intercept[ParquetException](write(d)).getMessage
    error("7" * 1000000) shouldContain "up to 10000 digits"
    // Values that no DECIMAL(9, 2) holds, without writing out their zeros
    error("1e1000000000") shouldContain "does not fit DECIMAL(9, 2)"
    error("-1e1000000000") shouldContain "does not fit DECIMAL(9, 2)"
    error("1e-1000000000") shouldContain "more than 2 digits"
    error("10000000") shouldContain "does not fit DECIMAL(9, 2)"
    error("0.001") shouldContain "more than 2 digits"
    error("0.011") shouldContain "more than 2 digits"
    for (text, expected) <- Seq(
        "9999999.99"    -> "9999999.99",
        "-0.01"         -> "-0.01",
        "1e6"           -> "1000000",
        "0.0100"        -> "0.01",
        "0e10"          -> "0",
        "0e-10"         -> "0",
        "0e1000000000"  -> "0",
        "0e-1000000000" -> "0"
      )
    do
      Parquet.readRows(write(text)).toSeq.map(_("d")) shouldBe Seq(BigDecimal(expected))
  }

  test("a decimal literal of a Parquet filter") {
    val file                  = write("1.50")
    def read(literal: String) =
      Parquet
        .open(file)
        .readRows(ParquetReadOptions.default.withFilter(ParquetFilter.col("d") === literal))
        .toSeq
    read("1.5").size shouldBe 1
    read("1.5" + "0" * (limit - 2)).size shouldBe 1
    val e = intercept[IllegalArgumentException](read("1.5" + "0" * (limit - 1)))
    e.getMessage shouldContain "up to 10000 digits"
  }

end BigNumberTextTest
