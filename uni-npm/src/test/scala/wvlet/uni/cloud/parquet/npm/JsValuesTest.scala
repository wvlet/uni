package wvlet.uni.cloud.parquet.npm

import wvlet.uni.cloud.parquet.ColumnVector.LongColumn
import wvlet.uni.cloud.parquet.ParquetException
import wvlet.uni.cloud.parquet.ParquetSchema
import wvlet.uni.cloud.parquet.ParquetType
import wvlet.uni.test.UniTest

class JsValuesTest extends UniTest:
  private val field =
    ParquetSchema.builder("record").required("t", ParquetType.TIME_MICROS).build().field("t").get

  private def time(micros: Long): Any = JsValues.value(
    LongColumn(field, Array(micros), null),
    0,
    JsValues.Mapping(timestampsAsBigInt = false)
  )

  test("write TIME values as HH:mm:ss.fffffffff") {
    time(86399999999L) shouldBe "23:59:59.999999000"
  }

  test("reject TIME values outside one day, also when they wrap into it") {
    Seq(1L << 61, 86400000000L, -1L).foreach { v =>
      intercept[ParquetException](time(v)).getMessage shouldContain "outside one day"
    }
  }

end JsValuesTest
