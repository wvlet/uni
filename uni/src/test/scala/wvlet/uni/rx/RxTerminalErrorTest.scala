package wvlet.uni.rx

import wvlet.uni.test.UniTest

import scala.concurrent.ExecutionContext
import scala.concurrent.Promise
import scala.util.Failure
import scala.util.Success

/**
  * A timed-out stream, and a transformRx whose function throws on its input's failure, end with
  * OnFailure, and nothing follows it.
  */
class RxTerminalErrorTest extends UniTest:

  // Deliver a promise's result within its completion
  private given ExecutionContext = ExecutionContext.parasitic

  private def bad  = IllegalStateException("bad")
  private def late = IllegalArgumentException("late")

  private def message(ev: RxEvent): String =
    ev match
      case OnNext(v) =>
        v.toString
      case OnError(e) =>
        s"error ${e.getMessage}"
      case OnFailure(_: Rx.TimeoutException) =>
        "failure timeout"
      case OnFailure(e) =>
        s"failure ${e.getMessage}"
      case OnCompletion =>
        "completion"

  /** What a runContinuously handler has seen so far */
  private class Probe(rx: RxOps[Any]):
    private val buf              = Seq.newBuilder[String]
    val subscription: Cancelable = RxRunner.runContinuously(rx)(ev => buf += message(ev))
    def seen: Seq[String]        = buf.result()

  /** Every event the operator sends, with no guard that drops the events after its end */
  private class RawProbe(rx: RxOps[Any]):
    private val buf              = Seq.newBuilder[String]
    val subscription: Cancelable =
      RxRunner().run(rx) { ev =>
        buf += message(ev)
        RxResult.Continue
      }

    def seen: Seq[String] = buf.result()

  private def never: Rx[Int] = Rx.future(Promise[Int]().future)

  private def timedOut(rx: RxTimeProvider ?=> RxOps[Any]): Seq[String] =
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val probe                      = Probe(rx)
    time.advance(100)
    time.pendingTasks shouldBe 0
    probe.seen

  test("timeout: ends with OnFailure") {
    timedOut(never.timeout(100)) shouldBe Seq("failure timeout")
  }

  test("timeout: recoverWith completes after its recovery stream") {
    timedOut(
      never
        .timeout(100)
        .recoverWith { case _: Rx.TimeoutException =>
          Rx.single(9)
        }
    ) shouldBe Seq("9", "completion")
  }

  test("timeout: recoverWith waits for an asynchronous recovery stream") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val p                          = Promise[Int]()
    val probe                      = Probe(
      never
        .timeout(100)
        .recoverWith { case _ =>
          Rx.future(p.future)
        }
    )
    time.advance(100)
    probe.seen shouldBe Seq.empty
    p.success(9)
    probe.seen shouldBe Seq("9", "completion")
  }

  test("timeout: recover, transform, and transformRx complete") {
    timedOut(
      never
        .timeout(100)
        .recover { case _ =>
          9
        }
    ) shouldBe Seq("9", "completion")
    timedOut(never.timeout(100).transform(_.getOrElse(9))) shouldBe Seq("9", "completion")
    timedOut(never.timeout(100).transformRx(_ => Rx.single(9))) shouldBe Seq("9", "completion")
  }

  test("timeout: concat does not go on to the next stream") {
    timedOut(never.timeout(100).concat(Rx.single(7))) shouldBe Seq("failure timeout")
  }

  test("timeout: a failure recovered inside concat goes on to the next stream") {
    timedOut(
      never
        .timeout(100)
        .recoverWith { case _ =>
          Rx.single(9)
        }
        .concat(Rx.single(7))
    ) shouldBe Seq("9", "7", "completion")
  }

  test("timeout: lastOption, take, and zip end") {
    timedOut(never.timeout(100).lastOption) shouldBe Seq("failure timeout")
    timedOut(never.timeout(100).take(1)) shouldBe Seq("failure timeout")
    timedOut(never.timeout(100).zip(Rx.variable(1))) shouldBe Seq("failure timeout")
  }

  test("timeout: merge and parFlatMap end, and cancel the other streams") {
    var cancels                    = 0
    given time: ManualTimeProvider = RxTimeProvider.manual()
    def other: Rx[Int]             = never.onCancel {
      cancels += 1
    }
    val merged = Probe(never.timeout(100).merge(other))
    time.advance(100)
    merged.seen shouldBe Seq("failure timeout")
    cancels shouldBe 1

    val par = Probe(
      Rx.fromSeq(Seq(1, 2))
        .parFlatMap(2) { x =>
          if x == 1 then
            never.timeout(100)
          else
            other
        }
    )
    time.advance(100)
    par.seen shouldBe Seq("failure timeout")
    cancels shouldBe 2
  }

  test("timeout: a live flatMap goes on when the nested stream recovers") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val probe                      = Probe(
      v.flatMap(_ =>
        never
          .timeout(100)
          .recoverWith { case _ =>
            Rx.single(9)
          }
      )
    )
    time.advance(100)
    v := 2
    time.advance(100)
    v.stop()
    probe.seen shouldBe Seq("9", "9", "completion")
  }

  test("timeout: an input that emits while it is cancelled sends nothing") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(Option.empty[Int])
    val probe                      = RawProbe(
      v.filter(_.isDefined)
        .onCancel {
          v := Some(1)
          v.setException(bad)
        }
        .timeout(100)
    )
    time.advance(100)
    probe.seen shouldBe Seq("failure timeout")
  }

  // A clock whose task runs while the input is being subscribed, as a timer thread may do
  private class ImmediateTime extends RxTimeProvider:
    private val manual                   = RxTimeProvider.manual()
    override def currentNanos: Long      = manual.currentNanos
    private var task: Option[() => Unit] = None
    def fire(): Unit                     = task.foreach(_())
    override def scheduleOnce(delayMillis: Long)(body: => Unit): Cancelable =
      task = Some(() => body)
      Cancelable(() => task = None)

    override def schedulePeriodically(initialDelayMillis: Long, periodMillis: Long)(
        body: => Unit
    ): Cancelable = Cancelable.empty

  test("timeout: an input that is still being subscribed is cancelled and sends nothing") {
    given time: ImmediateTime = ImmediateTime()
    val v                     = Rx.variable(1)
    var cancels               = 0
    val probe                 = RawProbe(
      v.filter { _ =>
          time.fire()
          true
        }
        .onCancel {
          cancels += 1
        }
        .timeout(100)
    )
    v := 2
    v.stop()
    probe.seen shouldBe Seq("failure timeout")
    cancels shouldBe 1
  }

  test("timeout: an OnError before the timeout is passed on, and the stream goes on") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val v                          = Rx.variable(1)
    val probe                      = Probe(
      v.map { x =>
          if x == 1 then
            throw bad
          x
        }
        .timeout(100)
    )
    time.advance(200)
    v := 2
    v.stop()
    probe.seen shouldBe Seq("error bad", "2", "completion")
  }

  test("transformRx: ends with OnFailure when its function throws on a failure") {
    val rx = Rx.exception[Int](bad).transformRx[Int](_ => throw late)
    Probe(rx).seen shouldBe Seq("failure late")
    RawProbe(rx).seen shouldBe Seq("failure late")
  }

  test("transformRx: recoverWith completes after its function throws on a failure") {
    Probe(
      Rx.exception[Int](bad)
        .transformRx[Int](_ => throw late)
        .recoverWith { case _: IllegalArgumentException =>
          Rx.single(9)
        }
    ).seen shouldBe Seq("9", "completion")
  }

  test("transformRx: nothing follows its failure, and the nested stream is cancelled") {
    val p       = Promise[Int]()
    val v       = Rx.variable(1)
    var cancels = 0
    val probe   = RawProbe(
      v.transformRx[Int] {
        case Success(_) =>
          Rx.future(p.future)
            .onCancel {
              cancels += 1
            }
        case Failure(_) =>
          throw late
      }
    )
    v.setException(bad)
    cancels shouldBe 1
    p.success(9)
    v := 2
    v.stop()
    probe.seen shouldBe Seq("failure late")
  }

  test("transformRx: a nested stream that fails while it is cancelled sends nothing") {
    val p     = Promise[Int]()
    val v     = Rx.variable(1)
    val probe = RawProbe(
      v.transformRx[Int] {
        case Success(_) =>
          Rx.future(Promise[Int]().future)
            .onCancel(p.failure(bad))
            .zip(Rx.future(p.future))
            .map(_ + _)
        case Failure(_) =>
          throw late
      }
    )
    v.setException(bad)
    probe.seen shouldBe Seq("failure late")
  }

  test("transformRx: a nested stream that is still being subscribed is cancelled") {
    val v       = Rx.variable(1)
    var cancels = 0
    val probe   = RawProbe(
      v.transformRx[Int] {
        case Success(_) =>
          Rx.variable(0)
            .map { x =>
              v.setException(bad)
              x
            }
            .onCancel {
              cancels += 1
            }
        case Failure(_) =>
          throw late
      }
    )
    probe.seen shouldBe Seq("failure late")
    cancels shouldBe 1
  }

  test("transformTry: recoverWith completes after its function throws") {
    val recover: Rx[Int] => Rx[Int] =
      _.recoverWith { case _: IllegalArgumentException =>
        Rx.single(9)
      }
    Probe(recover(Rx.single(1).transformTry[Int](_ => throw late))).seen shouldBe
      Seq("9", "completion")
    Probe(recover(Rx.exception[Int](bad).transformTry[Int](_ => throw late))).seen shouldBe
      Seq("9", "completion")
  }

  test("a source whose by-name argument throws ends with OnFailure") {
    Seq[Rx[Int]](Rx.fromSeq[Int](throw bad), Rx.single(1).flatMap(_ => Rx.fromSeq[Int](throw bad)))
      .foreach { rx =>
        Probe(rx).seen shouldBe Seq("failure bad")
        Probe(
          rx.recoverWith { case _ =>
            Rx.single(9)
          }
        ).seen shouldBe Seq("9", "completion")
      }
  }

  test("a failed RxBoundedQueue ends with OnFailure") {
    Seq(OnError(bad), OnFailure(bad)).foreach { ev =>
      val q = RxBoundedQueue[Int](4)
      q.add(OnNext(1))
      q.add(ev)
      Probe(
        q.recoverWith { case _ =>
          Rx.single(9)
        }
      ).seen shouldBe Seq("1", "9", "completion")
      // Reading on would report the failure forever
      val read = Seq.newBuilder[String]
      RxRunner.runContinuously(q.take(3))(e => read += message(e))
      read.result() shouldBe Seq("failure bad")
    }
  }

  test("a handler that throws does not end an open RxBoundedQueue") {
    // Elements taken from the buffer, or by a waiting reader
    Seq(true, false).foreach { buffered =>
      val q           = RxBoundedQueue[Int](4)
      def add(): Unit = Seq(1, 2).foreach(x => q.add(OnNext(x)))
      val read        = Seq.newBuilder[String]
      if buffered then
        add()
      RxRunner.runContinuously(q) { ev =>
        read += message(ev)
        if ev == OnNext(1) then
          throw bad
      }
      if !buffered then
        add()
      q.stop()
      read.result() shouldBe Seq("1", "error bad", "2", "completion")
    }
  }

  private val switches: Seq[(String, (Rx[Int], Int => Rx[Int]) => Rx[Int])] = Seq(
    "flatMap"     -> ((in, f) => in.flatMap(f)),
    "transformRx" -> ((in, f) => in.transformRx(t => f(t.get)))
  )

  for (name, switch) <- switches do
    test(s"${name}: a nested failure ends it, and a live input calls the function no more") {
      val v     = Rx.variable(1)
      val w     = Rx.variable(10)
      var calls = 0
      val probe = RawProbe(
        switch(
          v,
          _ =>
            calls += 1
            w
        )
      )
      w.setException(bad)
      v := 2
      v.setException(late)
      probe.seen shouldBe Seq("10", "failure bad")
      calls shouldBe 1
    }

    test(s"${name}: a nested timeout ends it") {
      given time: ManualTimeProvider = RxTimeProvider.manual()
      val v                          = Rx.variable(1)
      val probe                      = RawProbe(switch(v, _ => never.timeout(100)))
      time.advance(100)
      v := 2
      time.advance(100)
      v.stop()
      probe.seen shouldBe Seq("failure timeout")
    }

    test(s"${name}: a nested failure lets the concat cleanup of a one-shot input run") {
      val p       = Promise[Int]()
      var cleaned = 0
      val input   = Rx
        .future(p.future)
        .concat(
          Rx.single {
            cleaned += 1
            0
          }
        )
      val first = Seq.newBuilder[String]
      RxRunner.runOnce(switch(input, _ => Rx.exception[Int](bad)))(ev => first += message(ev))
      p.success(1)
      cleaned shouldBe 1
      first.result() shouldBe Seq("failure bad")
    }
  end for

  // What a handler that throws on 1 has seen
  private def throwingOn1(rx: RxOps[Any]): Seq[String] =
    val seen = Seq.newBuilder[String]
    RxRunner.runContinuously(rx) { ev =>
      seen += message(ev)
      if ev == OnNext(1) || ev == OnNext(Some(1)) then
        throw bad
    }
    seen.result()

  private val oneShots: Seq[(String, () => Rx[Any])] = Seq(
    "single" -> (() => Rx.single(1)),
    "const"  -> (() => Rx.const(1)),
    "async"  -> (
      () =>
        Rx.AsyncOp[Int](
          cb =>
            cb(Success(1));
            Cancelable.empty
          ,
          "test"
        )
    ),
    "lastOption" -> (() => Rx.fromSeq(Seq(0, 1)).lastOption.toRx)
  )

  for (name, source) <- oneShots do
    test(s"${name}: a handler that throws gets an OnError, then the completion") {
      throwingOn1(source()) shouldBe Seq(message(source0(source)), "error bad", "completion")
    }

    test(s"${name}: recoverWith, recover, flatMap, and merge complete after a handler throws") {
      val value = message(source0(source))
      throwingOn1(
        source().recoverWith { case _ =>
          Rx.single(9)
        }
      ) shouldBe Seq(value, "9", "completion")
      throwingOn1(
        source().recover { case _ =>
          9
        }
      ) shouldBe Seq(value, "9", "completion")
      throwingOn1(Rx.single(0).flatMap(_ => source())) shouldBe
        Seq(value, "error bad", "completion")
      throwingOn1(source().merge(Rx.empty)) shouldBe Seq(value, "error bad", "completion")
    }

  private def source0(source: () => Rx[Any]): RxEvent =
    var first: RxEvent = null
    RxRunner.runOnce(source())(first = _)
    first

  test("timer and nextFrame: recoverWith completes after a handler throws") {
    given time: ManualTimeProvider    = RxTimeProvider.manual()
    given frames: ManualFrameProvider = RxFrameProvider.manual()
    Seq[(Rx[Any], () => Unit)](
      Rx.delay(10, java.util.concurrent.TimeUnit.MILLISECONDS) -> (() => time.advance(10): Unit),
      Rx.nextFrame -> (() => frames.advanceFrame(): Unit)
    ).foreach { (rx, fire) =>
      val seen  = Seq.newBuilder[String]
      var first = true
      RxRunner.runContinuously(
        rx.recoverWith { case _ =>
          Rx.single(9)
        }
      ) { ev =>
        seen += message(ev)
        if first then
          first = false
          throw bad
      }
      fire()
      seen.result().drop(1) shouldBe Seq("9", "completion")
    }
  }

  test("a live input goes on when the handler of its one-shot nested stream throws") {
    val v    = Rx.variable(1)
    val seen = Seq.newBuilder[String]
    RxRunner.runContinuously(v.flatMap(x => Rx.single(x))) { ev =>
      seen += message(ev)
      if ev == OnNext(1) then
        throw bad
    }
    v := 2
    v.stop()
    seen.result() shouldBe Seq("1", "error bad", "2", "completion")
  }

  test("flatMap: an input failure ends it, and cancels the nested stream") {
    val v       = Rx.variable(1)
    val w       = Rx.variable(10)
    var cancels = 0
    val probe   = RawProbe(
      v.flatMap(_ =>
        w.onCancel {
          cancels += 1
        }
      )
    )
    v.setException(bad)
    w := 11
    cancels shouldBe 1
    probe.seen shouldBe Seq("10", "failure bad")
  }

  test("a live input is cancelled at its next value after a nested failure") {
    for (name, switch) <- switches do
      val v       = Rx.variable(1)
      val w       = Rx.variable(10)
      var cancels = 0
      RawProbe(
        switch(
          v.onCancel {
            cancels += 1
          },
          _ => w
        )
      )
      w.setException(bad)
      cancels shouldBe 0
      v := 2
      cancels shouldBe 1
  }

  test("a handler that throws on the error too still gets the completion") {
    val seen = Seq.newBuilder[String]
    try
      RxRunner.runContinuously(Rx.single(1)) { ev =>
        seen += message(ev)
        if ev != OnCompletion then
          throw bad
      }
    catch
      case _: IllegalStateException =>
    seen.result() shouldBe Seq("1", "error bad", "completion")
  }

  test("flatMap completes after a handler throws on a nested fromSeq") {
    throwingOn1(Rx.single(0).flatMap(_ => Rx.fromSeq(Seq(1, 2)))) shouldBe
      Seq("1", "error bad", "completion")
  }

  test("materialize sends one end after a handler throws") {
    var first = true
    val seen  = Seq.newBuilder[String]
    RxRunner().run(Rx.single(1).materialize) { ev =>
      seen += message(ev).takeWhile(_ != '(')
      if first then
        first = false
        throw bad
      RxResult.Continue
    }
    seen.result() shouldBe Seq("Success", "Failure", "completion")
  }

  for (name, switch) <- switches do
    test(s"${name}: a handler that throws on the failure does not lose the input's cleanup") {
      val p       = Promise[Int]()
      var cleaned = 0
      val input   = Rx
        .future(p.future)
        .concat(
          Rx.single {
            cleaned += 1
            0
          }
        )
      RxRunner.runContinuously(switch(input, _ => Rx.exception[Int](bad))) {
        case OnFailure(_) =>
          throw late
        case _ =>
      }
      p.success(1)
      cleaned shouldBe 1
    }

    test(s"${name}: a nested stream that fails while it is replaced does not end it") {
      val v     = Rx.variable(1)
      val probe = RawProbe(
        switch(
          v,
          x =>
            if x == 1 then
              val y = Rx.variable(0)
              Rx.variable(0).onCancel(y.setException(bad)).zip(y).map(_ + _)
            else
              Rx.single(x)
        )
      )
      v := 2
      v.stop()
      probe.seen shouldBe Seq("0", "2", "completion")
    }
  end for

  test("materialize completes when the handler throws on the error value") {
    val seen = Seq.newBuilder[String]
    RxRunner.runContinuously(Rx.single(1).map[Int](_ => throw bad).materialize) { ev =>
      seen += message(ev).takeWhile(_ != '(')
      if seen.result().size == 1 then
        throw late
    }
    seen.result() shouldBe Seq("Failure", "error late", "completion")
  }

end RxTerminalErrorTest
