package wvlet.uni.io.codec

import wvlet.uni.test.UniTest

/**
  * Replays the boundary cases that `spec/lean/UniSpec/DecodeBounds.lean` evaluates: the range check
  * must accept exactly the ranges inside the array, and the size check exactly the sizes the input
  * can encode, whatever their sums overflow to.
  */
class DecodeBoundsSpecTest extends UniTest:

  test("checkRange and checkExpansion agree with the Lean model on every boundary case") {
    DecodeBoundsSpecCases.cases.size shouldBe 618
    for c <- DecodeBoundsSpecCases.cases do
      c.split(" ").toList match
        case List("range", size, offset, length, ok) =>
          val accepted =
            try
              DecodeBounds.checkRange("spec", size.toInt, offset.toInt, length.toInt)
              true
            catch
              case _: IndexOutOfBoundsException =>
                false
          if accepted != ok.toBoolean then
            fail(s"${c}: checkRange accepted=${accepted}")
          DecodeBounds.inRange(size.toInt, offset.toInt, length.toInt) shouldBe ok.toBoolean
        case List("expansion", ratio, length, size, ok) =>
          val accepted =
            try
              DecodeBounds.checkExpansion("spec", length.toInt, size.toLong, ratio.toLong)
              true
            catch
              case _: CodecException =>
                false
          if accepted != ok.toBoolean then
            fail(s"${c}: checkExpansion accepted=${accepted}")
        case _ =>
          fail(s"unknown case: ${c}")
  }

end DecodeBoundsSpecTest
