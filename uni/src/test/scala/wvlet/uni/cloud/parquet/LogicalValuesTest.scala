package wvlet.uni.cloud.parquet

import wvlet.uni.cloud.parquet.format.LogicalType
import wvlet.uni.cloud.parquet.format.PhysicalType
import wvlet.uni.cloud.parquet.format.Repetition
import wvlet.uni.test.UniTest

class LogicalValuesTest extends UniTest:
  private def field(logical: Option[LogicalType]) = ParquetField.Primitive(
    name = "iv",
    repetition = Repetition.OPTIONAL,
    physicalType = PhysicalType.FIXED_LEN_BYTE_ARRAY,
    typeLength = 12,
    logicalType = logical,
    path = Seq("iv"),
    maxDefinitionLevel = 1,
    maxRepetitionLevel = 0,
    columnIndex = 0
  )

  // 1 month, 2 days, 3 millis as little-endian ints
  private val interval = Array[Byte](1, 0, 0, 0, 2, 0, 0, 0, 3, 0, 0, 0)

  test("should keep INTERVAL values as bytes when binary columns are read as text") {
    val data = Array[Byte](9) ++ interval ++ Array[Byte](9)
    LogicalValues.fromBinary(
      data,
      1,
      12,
      field(Some(LogicalType.Interval)),
      binaryAsString = true
    ) match
      case b: Array[Byte] =>
        b.toSeq shouldBe interval.toSeq
      case other =>
        fail(s"expected bytes, got ${other}")
  }

  test("should still read plain binary as text when asked") {
    LogicalValues.fromBinary("ab".getBytes, 0, 2, field(None), binaryAsString = true) shouldBe "ab"
  }

end LogicalValuesTest
