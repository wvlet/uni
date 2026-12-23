package wvlet.uni.rx

import wvlet.uni.test.UniTest

/**
  * How join and zip combine the errors of their inputs. The sources are raw, so they see an
  * exception of the operator, which RxQueue would hide.
  */
class RxJoinErrorTest extends UniTest:

  private type Op = (Rx[Int], Rx[Int]) => Rx[(Int, Int)]

  private val ops: Seq[(String, Op)] = Seq("join" -> (_.join(_)), "zip" -> (_.zip(_)))

  /** A source that sends events when the test asks, and does nothing else */
  private class Raw extends RxVar[Int](0):
    private var sink: RxEvent => Any                               = _ => ()
    override def foreachEvent[U](effect: RxEvent => U): Cancelable =
      sink = effect
      Cancelable.empty

    def send(ev: RxEvent): Unit = sink(ev)

  private def run(op: Op, events: (Int, RxEvent)*): Seq[RxEvent] =
    val sources = Seq(Raw(), Raw())
    val seen    = Seq.newBuilder[RxEvent]
    RxRunner().run(op(sources(0), sources(1))) { ev =>
      seen += ev
      RxResult.Continue
    }
    events.foreach((i, ev) => sources(i).send(ev))
    seen.result()

  private def suppressed(e: Throwable): List[Throwable] = e.getSuppressed.toList

  ops.foreach { (name, op) =>
    test(s"${name}: two inputs report the same OnError") {
      val e = IllegalStateException("bad")
      run(op, 0 -> OnError(e), 1 -> OnError(e)) shouldBe Seq(OnError(e), OnError(e))
      suppressed(e) shouldBe Nil
    }

    test(s"${name}: two inputs fail with the same exception") {
      val e = IllegalStateException("bad")
      run(op, 0 -> OnError(e), 1 -> OnFailure(e)) shouldBe Seq(OnError(e), OnFailure(e))
      run(op, 1 -> OnError(e), 0 -> OnFailure(e)) shouldBe Seq(OnError(e), OnFailure(e))
      suppressed(e) shouldBe Nil
    }

    test(s"${name}: nothing follows a failure") {
      val e = IllegalStateException("bad")
      run(op, 0 -> OnFailure(e), 1 -> OnFailure(e)) shouldBe Seq(OnFailure(e))
    }

    test(s"${name}: a failure carries the other input's error") {
      val e1 = IllegalStateException("bad1")
      val e2 = IllegalStateException("bad2")
      run(op, 0 -> OnError(e1), 1 -> OnFailure(e2)) shouldBe Seq(OnError(e1), OnFailure(e1))
      suppressed(e1) shouldBe List(e2)
    }

    test(s"${name}: repeated reports suppress an exception once") {
      val e1 = IllegalStateException("bad1")
      val e2 = IllegalStateException("bad2")
      run(op, 0 -> OnError(e1), 1 -> OnError(e2), 1 -> OnError(e2), 0 -> OnError(e1)).size shouldBe
        4
      suppressed(e1) shouldBe List(e2)
      suppressed(e2) shouldBe Nil
    }
  }

  test("three inputs that share an exception") {
    val e1      = IllegalStateException("bad1")
    val e2      = IllegalStateException("bad2")
    val sources = Seq(Raw(), Raw(), Raw())
    val seen    = Seq.newBuilder[RxEvent]
    RxRunner().run(sources(0).join(sources(1), sources(2))) { ev =>
      seen += ev
      RxResult.Continue
    }
    sources(0).send(OnError(e1))
    sources(1).send(OnError(e2))
    sources(2).send(OnFailure(e2))
    seen.result() shouldBe Seq(OnError(e1), OnError(e1), OnFailure(e1))
    suppressed(e1) shouldBe List(e2)
  }

  test("exceptions that suppress each other can be printed") {
    val e1 = IllegalStateException("bad1")
    val e2 = IllegalStateException("bad2")
    // Another operator has the same inputs in the other order
    run(_.join(_), 0 -> OnError(e1), 1 -> OnError(e2)).size shouldBe 2
    run(_.join(_), 0 -> OnError(e2), 1 -> OnError(e1)).size shouldBe 2
    val out = java.io.StringWriter()
    e1.printStackTrace(java.io.PrintWriter(out, true))
    out.toString shouldContain "bad1"
  }

end RxJoinErrorTest
