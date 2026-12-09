package wvlet.uni.cloud.iceberg

import wvlet.uni.test.UniTest

import java.time.LocalDate

class IcebergBucketTest extends UniTest:
  test("should hash values as the Iceberg spec's examples do") {
    IcebergBucket.hash(34) shouldBe 2017239379
    IcebergBucket.hash(34L) shouldBe 2017239379
    IcebergBucket.hash(LocalDate.of(2017, 11, 16)) shouldBe -653330422
    IcebergBucket.hash("iceberg") shouldBe 1210000089
    IcebergBucket.hash(Array[Byte](0, 1, 2, 3)) shouldBe -188683207
  }

  test("should put a value in a non-negative bucket") {
    (0 until 1000).foreach { i =>
      val b = IcebergBucket.of(i.toLong * 7919, 16)
      (b >= 0 && b < 16) shouldBe true
    }
    IcebergBucket.of(34, 16) shouldBe (2017239379 % 16)
  }

  test("should read bucket counts from transform names") {
    IcebergBucket.countOf("bucket[16]") shouldBe Some(16)
    IcebergBucket.countOf("identity") shouldBe None
    IcebergBucket.countOf("bucket[0]") shouldBe None
    IcebergBucket.transformName(8) shouldBe "bucket[8]"
  }
