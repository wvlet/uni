package wvlet.uni.rx

import wvlet.uni.test.UniTest

class RxAwaitCancelTest extends UniTest:

  test("await cancels a source that is still running") {
    var cancelled = 0
    val v         = Rx.variable(1)
    v.onCancel(cancelled += 1).await shouldBe 1
    cancelled shouldBe 1
  }

  test("await cancels a source that reported an error") {
    var cancelled = 0
    val rx        = Rx
      .variable(1)
      .onCancel(cancelled += 1)
      .map[Int](_ => throw IllegalStateException("expected failure"))
    intercept[IllegalStateException](rx.await).getMessage shouldBe "expected failure"
    cancelled shouldBe 1
  }

  test("runOnce leaves its source running until the caller cancels") {
    var cancelled = 0
    val events    = Seq.newBuilder[RxEvent]
    val c         = RxRunner.runOnce(Rx.variable(1).onCancel(cancelled += 1))(events += _)
    events.result() shouldBe Seq(OnNext(1))
    cancelled shouldBe 0
    c.cancel
    cancelled shouldBe 1
  }

end RxAwaitCancelTest
