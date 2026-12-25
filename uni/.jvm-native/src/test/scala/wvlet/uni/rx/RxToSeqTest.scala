package wvlet.uni.rx

import wvlet.uni.test.UniTest

import java.util.concurrent.TimeUnit

/** `toSeq` of streams that emit on another thread */
class RxToSeqTest extends UniTest:

  private def delayed[A](values: A*): Rx[A] = Rx
    .delay(20, TimeUnit.MILLISECONDS)
    .flatMap(_ => Rx.fromSeq(values))

  test("wait for values from another thread") {
    delayed(1, 2, 3).toSeq shouldBe Seq(1, 2, 3)
  }

  test("wait for the end after the first values") {
    Rx.fromSeq(Seq(1, 2)).concat(delayed(3, 4)).toSeq shouldBe Seq(1, 2, 3, 4)
  }

  test("throw a failure from another thread to the caller") {
    val failure = IllegalStateException("late")
    val e       = intercept[IllegalStateException] {
      delayed(1).concat(delayed(2).map(_ => throw failure)).toSeq
    }
    (e eq failure) shouldBe true
  }

  test("throw the failure of a synchronous stream") {
    intercept[IllegalStateException] {
      Rx.fromSeq(Seq(1, 2)).concat(Rx.exception(IllegalStateException("now"))).toSeq
    }.getMessage shouldBe "now"
  }

  test("throw an Error as it is") {
    val error = AssertionError("broken")
    val e     = intercept[AssertionError] {
      Rx.exception(error).toSeq
    }
    (e eq error) shouldBe true
  }

  test("collect a synchronous stream and an empty one") {
    Rx.fromSeq(1 to 5).toSeq shouldBe (1 to 5)
    Rx.empty[Int].toSeq shouldBe Seq.empty
  }

end RxToSeqTest
