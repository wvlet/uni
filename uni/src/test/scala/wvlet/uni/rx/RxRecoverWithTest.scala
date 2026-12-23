package wvlet.uni.rx

import wvlet.uni.test.UniTest

import java.util.concurrent.TimeUnit
import scala.concurrent.ExecutionContext
import scala.concurrent.Promise

/**
  * recoverWith, and the other operators that run a nested stream, when a stream reports an OnError
  * and goes on. Asynchronous streams are promises completed by the test, so that each case has one
  * event order on every platform.
  */
class RxRecoverWithTest extends UniTest:

  // Deliver a promise's result within its completion
  private given ExecutionContext = ExecutionContext.parasitic

  private def bad  = IllegalStateException("bad")
  private def late = IllegalArgumentException("late")

  /** What a runContinuously handler has seen so far */
  private class Probe(rx: RxOps[Int]):
    private val buf              = Seq.newBuilder[String]
    val subscription: Cancelable =
      RxRunner.runContinuously(rx) {
        case OnNext(v) =>
          buf += v.toString
        case OnError(e) =>
          buf += s"error ${e.getMessage}"
        case OnFailure(e) =>
          buf += s"failure ${e.getMessage}"
        case OnCompletion =>
          buf += "completion"
      }

    def seen: Seq[String] = buf.result()

  // An OnError, then the input's completion
  private def throwing: Rx[Int] = Rx.single(1).map[Int](_ => throw bad)

  // Throws on 1, then waits for the promise
  private def errorThenWait(p: Promise[Int]): Rx[Int] = Rx
    .fromSeq(Seq(1, 2))
    .map { x =>
      if x == 1 then
        throw late
      x
    }
    .flatMap(_ => Rx.future(p.future))

  private val inputs: Seq[(String, () => Rx[Int])] = Seq(
    "map"           -> (() => throwing),
    "flatMap"       -> (() => Rx.single(1).flatMap[Int](_ => throw bad)),
    "flatMap chain" -> (
      () =>
        (1 to 3).foldLeft(Rx.single(0): Rx[Int]) { (rx, i) =>
          rx.flatMap { v =>
            if i == 3 then
              throw bad
            Rx.single(v + i)
          }
        }
    ),
    // The same cases for an input that ends with the failure
    "exception" -> (() => Rx.exception[Int](bad))
  )

  inputs.foreach { (name, input) =>
    test(s"${name}: a synchronous recovery") {
      Probe(
        input().recoverWith { case _ =>
          Rx.single(9)
        }
      ).seen shouldBe Seq("9", "completion")
      Probe(
        input().recoverWith { case e =>
          Rx.exception[Int](e)
        }
      ).seen shouldBe Seq("failure bad")
    }

    test(s"${name}: an asynchronous recovery that succeeds") {
      val p     = Promise[Int]()
      val probe = Probe(
        input().recoverWith { case _ =>
          Rx.future(p.future)
        }
      )
      probe.seen shouldBe Seq.empty
      p.success(9)
      probe.seen shouldBe Seq("9", "completion")
    }

    test(s"${name}: an asynchronous recovery that fails") {
      val p     = Promise[Int]()
      val probe = Probe(
        input().recoverWith { case _ =>
          Rx.future(p.future)
        }
      )
      probe.seen shouldBe Seq.empty
      p.failure(late)
      probe.seen shouldBe Seq("failure late")
    }

    test(s"${name}: an asynchronous recovery that is cancelled") {
      val p        = Promise[Int]()
      var cancels  = 0
      val recovery = Rx
        .future(p.future)
        .onCancel {
          cancels += 1
        }
      val probe = Probe(
        input().recoverWith { case _ =>
          recovery
        }
      )
      probe.subscription.cancel
      cancels shouldBe 1
      p.success(9)
      probe.seen shouldBe Seq.empty
    }
  }

  test("recover after a timer, for an input that throws after a timer") {
    Rx.delay(1, TimeUnit.MILLISECONDS)
      .map[Int](_ => throw bad)
      .recoverWith { case e =>
        Rx.delay(1, TimeUnit.MILLISECONDS).flatMap(_ => Rx.exception[Int](e))
      }
      .materialize
      .map { r =>
        r.isFailure shouldBe true
      }
  }

  test("the recovery ends before the input") {
    val input = Rx.variable(1)
    val probe = Probe(
      input
        .map { x =>
          if x == 1 then
            throw bad
          x
        }
        .recoverWith { case _ =>
          Rx.single(9)
        }
    )
    probe.seen shouldBe Seq("9")
    input.stop()
    probe.seen shouldBe Seq("9", "completion")
  }

  test("the next input value replaces a pending recovery") {
    val p     = Promise[Int]()
    val input = Rx.variable(1)
    val probe = Probe(
      input
        .map { x =>
          if x == 1 then
            throw bad
          x
        }
        .recoverWith { case _ =>
          Rx.future(p.future)
        }
    )
    input := 2
    // A late failure of the replaced recovery does not end the operator
    p.failure(late)
    input := 3
    input.stop()
    probe.seen shouldBe Seq("2", "3", "completion")
  }

  test("a recovery function that throws does not hold back the completion") {
    val p     = Promise[Int]()
    val input = Rx.variable(1)
    val probe = Probe(
      input
        .map[Int] { x =>
          if x == 1 then
            throw bad
          else
            throw late
        }
        .recoverWith {
          case _: IllegalStateException =>
            Rx.future(p.future)
          case _: IllegalArgumentException =>
            throw IllegalStateException("no recovery")
        }
    )
    input := 2
    input.stop()
    probe.seen shouldBe Seq("error no recovery", "completion")
    Probe(
      Rx.exception[Int](bad)
        .recoverWith { case _ =>
          throw late
        }
    ).seen shouldBe Seq("failure late")
  }

  test("nothing follows a failed recovery, and its input is cancelled") {
    val p       = Promise[Int]()
    val input   = Rx.variable(1)
    var cancels = 0
    val probe   = Probe(
      input
        .onCancel {
          cancels += 1
        }
        .map[Int](_ => throw bad)
        .recoverWith { case _ =>
          Rx.future(p.future)
        }
        .concat(Rx.single(7))
    )
    p.failure(late)
    cancels shouldBe 1
    input := 2
    input.stop()
    probe.seen shouldBe Seq("failure late")
  }

  test("a recovery that fails while it is replaced does not end the operator") {
    val p     = Promise[Int]()
    val input = Rx.variable(1)
    val probe = Probe(
      input
        .map { x =>
          if x == 1 then
            throw bad
          x
        }
        .recoverWith { case _ =>
          // Cancelling the first source fails the second one, which is still subscribed
          Rx.future(Promise[Int]().future)
            .onCancel(p.failure(late))
            .zip(Rx.future(p.future))
            .map(_ + _)
        }
    )
    input := 2
    input.stop()
    probe.seen shouldBe Seq("2", "completion")
  }

  test("an unrecovered failure of the input drops a pending recovery") {
    val p     = Promise[Int]()
    val input = Rx.variable(1)
    val probe = Probe(
      input
        .map[Int](_ => throw bad)
        .recoverWith { case _: IllegalStateException =>
          Rx.future(p.future)
        }
    )
    input.setException(late)
    p.success(9)
    probe.seen shouldBe Seq("failure late")
  }

  // An OnError of a nested stream does not end it, whichever operator runs the stream
  private val nesting: Seq[(String, Rx[Int] => Rx[Int])] = Seq(
    "flatMap"     -> (rx => Rx.single(1).flatMap(_ => rx)),
    "transformRx" -> (rx => throwing.transformRx(_ => rx)),
    "recoverWith" -> (
      rx =>
        throwing.recoverWith { case _ =>
          rx
        }
    ),
    "recoverWith of a failure" -> (
      rx =>
        Rx.exception[Int](bad)
          .recoverWith { case _ =>
            rx
          }
    )
  )

  nesting.foreach { (name, nest) =>
    test(s"${name}: a nested stream goes on after an OnError") {
      val p     = Promise[Int]()
      val probe = Probe(nest(errorThenWait(p)))
      probe.seen shouldBe Seq("error late")
      p.success(9)
      probe.seen shouldBe Seq("error late", "9", "completion")
    }

    test(s"${name}: a nested parFlatMap goes on after its function throws") {
      val p     = Promise[Int]()
      val probe = Probe(
        nest(
          Rx.fromSeq(Seq(1, 2))
            .parFlatMap(2) { x =>
              if x == 1 then
                throw late
              Rx.future(p.future)
            }
        )
      )
      p.success(9)
      probe.seen shouldBe Seq("error late", "9", "completion")
    }

    val combines: Seq[(String, (Rx[Int], Rx[Int]) => Rx[Int])] = Seq(
      "zip"  -> ((a, b) => a.zip(b).map(_ + _)),
      "join" -> ((a, b) => a.join(b).map(_ + _))
    )
    combines.foreach { (combineName, combine) =>
      test(s"${name}: a nested ${combineName} goes on after a function of its source throws") {
        val a     = Rx.variable(1)
        val b     = Rx.variable(10)
        val probe = Probe(
          nest(
            combine(
              a.map { x =>
                if x == 1 then
                  throw late
                x
              },
              b
            )
          )
        )
        a := 2
        a.stop()
        b.stop()
        probe.seen.distinct shouldBe Seq("error late", "12", "completion")
      }
    }

    // Each handler throws while handling an OnError, which does not end the nested stream either
    val handlers: Seq[(String, Rx[Int] => Rx[Int])] = Seq(
      "recover" -> (
        _.recover { case _ =>
          throw bad
        }
      ),
      "recoverWith" -> (
        _.recoverWith { case _ =>
          throw bad
        }
      ),
      "transformRx" -> (
        _.transformRx[Int] {
          case scala.util.Success(v) =>
            Rx.single(v)
          case scala.util.Failure(_) =>
            throw bad
        }
      )
    )
    handlers.foreach { (handlerName, handler) =>
      test(s"${name}: a nested stream goes on after the function of ${handlerName} throws") {
        val p     = Promise[Int]()
        val probe = Probe(nest(handler(errorThenWait(p))))
        p.success(9)
        probe.seen shouldBe Seq("error bad", "9", "completion")
      }
    }

    test(s"${name}: a nested stream that times out still ends") {
      val never = Rx.future(Promise[Int]().future)
      nest(never.timeout(1, TimeUnit.MILLISECONDS))
        .recover { case _: Rx.TimeoutException =>
          9
        }
        .map(_ shouldBe 9)
    }
  }

  test("runOnce still runs a concat after a recovered failure") {
    var closed = false
    RxRunner.runOnce(
      Rx.exception[Int](bad)
        .recoverWith { case _ =>
          Rx.single(9)
        }
        .concat(
          Rx.single {
            closed = true
            0
          }
        )
    )(_ => ())
    closed shouldBe true
  }

  test("cancel a recovery stream that is being subscribed") {
    def cancelledWhileRecovering(fail: RxVar[Int] => Unit): Boolean =
      var cancelled    = false
      var subscription = Cancelable.empty
      val source       = Rx.variable(1)
      val recovery     = Rx
        .variable(2)
        .onCancel {
          cancelled = true
        }
      subscription =
        RxRunner.runContinuously(
          source
            .map { x =>
              if x < 0 then
                throw IllegalArgumentException("negative")
              x
            }
            .recoverWith { case _ =>
              subscription.cancel
              recovery
            }
        )(_ => ())
      fail(source)
      cancelled

    // The failure ends the source, and the error doesn't
    cancelledWhileRecovering(_.setException(IllegalStateException("failed"))) shouldBe true
    cancelledWhileRecovering(_ := -1) shouldBe true
  }

end RxRecoverWithTest
