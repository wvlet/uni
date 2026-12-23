/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.rx

import wvlet.uni.test.UniTest

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Random

/**
  * merge, parFlatMap, and parSequenceN whose streams emit from several threads: downstream code
  * runs outside the operator's lock, so operators that reach into each other cannot deadlock. Every
  * wait has a timeout, so a regression fails instead of hanging.
  */
class RxFanInThreadTest extends UniTest:

  private def await(latch: CountDownLatch): Boolean = latch.await(20, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private val joins: Seq[(String, (Rx[Int], Rx[Int]) => Rx[Int])] = Seq(
    "merge"      -> ((a, b) => a.merge(b)),
    "parFlatMap" -> ((a, b) => Rx.fromSeq(Seq(a, b)).parFlatMap(2)(x => x))
  )

  // An operator with two inputs. The subscriber sees each event, and `hook` may block
  private class Probe(join: (Rx[Int], Rx[Int]) => Rx[Int], hook: RxEvent => RxResult):
    val a            = RxQueue[Int]()
    val b            = RxQueue[Int]()
    val events       = ConcurrentLinkedQueue[RxEvent]()
    val overlapped   = AtomicBoolean(false)
    private val busy = AtomicInteger(0)

    val subscription: Cancelable =
      RxRunner().run(join(a, b)) { ev =>
        if busy.incrementAndGet() > 1 then
          overlapped.set(true)
        events.add(ev)
        try hook(ev)
        finally busy.decrementAndGet()
      }

    def seen: Seq[String] = events
      .asScala
      .toSeq
      .map {
        case OnNext(v) =>
          v.toString
        case OnError(e) =>
          s"error ${e.getMessage}"
        case OnFailure(e) =>
          s"failure ${e.getMessage}"
        case OnCompletion =>
          "completion"
      }

  end Probe

  private def answer(ev: RxEvent): RxResult =
    if ev.isInstanceOf[OnEnd] then
      RxResult.Stop
    else
      RxResult.Continue

  private val triggers: Seq[(String, Probe => Unit)] = Seq(
    "value"      -> (_.a.put(1)),
    "completion" -> { p =>
      p.a.stop()
      p.b.stop()
    },
    "error"   -> (_.a.add(OnError(IllegalStateException("bad")))),
    "failure" -> (_.a.add(OnFailure(IllegalStateException("bad"))))
  )

  private val reactions: Seq[(String, Probe => Unit)] = Seq(
    "sending a value" -> (_.b.put(2)),
    "failing"         -> (_.b.add(OnFailure(IllegalStateException("late")))),
    "cancelling"      -> (_.subscription.cancel)
  )

  for
    (name, join)        <- joins
    (trigger, fire)     <- triggers
    (reaction, reactTo) <- reactions
  do
    test(s"${name}: ${reaction} from a ${trigger} of another operator does not deadlock") {
      // Two operators deliver at the same time, and each reaches into the other
      val both   = CountDownLatch(2)
      val done   = CountDownLatch(2)
      val others = AtomicReference[Map[Int, Probe]](Map.empty)

      def probe(id: Int): Probe =
        val first = AtomicBoolean(true)
        Probe(
          join,
          ev =>
            if first.compareAndSet(true, false) then
              both.countDown()
              if both.await(20, TimeUnit.SECONDS) then
                reactTo(others.get()(1 - id))
                done.countDown()
            answer(ev)
        )

      val p0 = probe(0)
      val p1 = probe(1)
      others.set(Map(0 -> p0, 1 -> p1))
      daemon(fire(p0))
      daemon(fire(p1))
      await(done) shouldBe true
    }

  end for

  for (name, join) <- joins do
    // Deliver a first value on another thread, run `body` while its delivery is blocked, then let
    // it return `result` and wait for the thread
    def whileDelivering(result: => RxResult)(body: Probe => Unit): Probe =
      val entered  = CountDownLatch(1)
      val release  = CountDownLatch(1)
      val finished = CountDownLatch(1)
      val first    = AtomicBoolean(true)
      val p        = Probe(
        join,
        ev =>
          if first.compareAndSet(true, false) then
            entered.countDown()
            await(release)
            result
          else
            answer(ev)
      )
      daemon {
        try p.a.put(1)
        finally finished.countDown()
      }
      await(entered) shouldBe true
      // The body runs aside, so a regression that blocks it fails the test
      val bodyDone = CountDownLatch(1)
      val failure  = AtomicReference[Throwable](null)
      daemon {
        try
          body(p)
        catch
          case e: Throwable =>
            failure.set(e)
        finally
          bodyDone.countDown()
      }
      val notBlocked = bodyDone.await(10, TimeUnit.SECONDS)
      release.countDown()
      notBlocked shouldBe true
      await(finished) shouldBe true
      Option(failure.get()) shouldBe None
      p.overlapped.get shouldBe false
      p
    end whileDelivering

    test(s"${name} delivers values before an end that comes during a delivery") {
      whileDelivering(RxResult.Continue) { p =>
        p.b.put(2)
        p.b.put(3)
        p.b.add(OnFailure(IllegalStateException("bad")))
        p.b.put(4)
      }.seen shouldBe Seq("1", "2", "3", "failure bad")
    }

    test(s"${name} delivers one end, after the last value") {
      val p =
        whileDelivering(RxResult.Continue) { p =>
          p.b.put(2)
          p.b.stop()
        }
      p.a.put(3)
      p.a.stop()
      p.a.put(4)
      p.seen shouldBe Seq("1", "2", "3", "completion")
    }

    test(s"${name} drops queued events after a downstream Stop") {
      whileDelivering(RxResult.Stop) { p =>
        p.b.put(2)
        p.b.add(OnFailure(IllegalStateException("bad")))
      }.seen shouldBe Seq("1")
    }

    test(s"${name} cancels the other streams after a downstream Stop") {
      val p = whileDelivering(RxResult.Stop)(_ => ())
      p.b.put(2)
      // Nobody reads the queue any more, so the value stays in it
      var left: Option[Any] = None
      RxRunner.runOnce(p.b.next) {
        case OnNext(v) =>
          left = Some(v)
        case _ =>
      }
      left shouldBe Some(OnNext(2))
    }

    test(s"${name} delivers nothing more after a cancel") {
      whileDelivering(RxResult.Continue) { p =>
        p.b.put(2)
        p.subscription.cancel
        p.b.put(3)
      }.seen shouldBe Seq("1")
    }

    test(s"${name} goes on after the downstream throws") {
      val p =
        whileDelivering(throw ThrownInHook()) { p =>
          p.b.put(2)
        }
      p.b.put(3)
      // The value's own source reports the exception as an error, after the queued value
      p.seen shouldBe Seq("1", "2", "error thrown", "3")
    }

    test(s"${name} reports an exception on another source's value as an error") {
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val p       = Probe(
        join,
        {
          case OnNext(1) =>
            entered.countDown()
            await(release)
            RxResult.Continue
          case OnNext(2) =>
            throw ThrownInHook()
          case ev =>
            answer(ev)
        }
      )
      val t = daemon(p.a.put(1))
      await(entered) shouldBe true
      val sender = daemon(p.b.put(2))
      sender.join(10000)
      release.countDown()
      t.join(20000)
      p.b.put(3)
      p.a.put(4)
      // The error ends the failed slot of parFlatMap, as without contention
      val fromFailed =
        if name == "merge" then
          Seq("3")
        else
          Nil
      p.seen shouldBe Seq("1", "2", "error thrown") ++ fromFailed ++ Seq("4")
    }

    test(s"${name} keeps the delivering source when another's error makes the downstream throw") {
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val seen    = ConcurrentLinkedQueue[String]()
      val errors  = RxQueue[Int]()
      val t       = daemon {
        RxRunner().run(join(errors, Rx.fromSeq(Seq(1, 2, 3)))) {
          case OnNext(v) =>
            seen.add(v.toString)
            if v == 1 then
              entered.countDown()
              await(release)
            RxResult.Continue
          case OnError(_) =>
            throw ThrownInHook()
          case ev =>
            seen.add("end")
            answer(ev)
        }
      }
      await(entered) shouldBe true
      val sender = daemon {
        errors.add(OnError(IllegalStateException("bad")))
        errors.stop()
      }
      sender.join(10000)
      sender.isAlive shouldBe false
      release.countDown()
      t.join(20000)
      seen.asScala.toSeq shouldBe Seq("1", "2", "3", "end")
    }

    test(s"${name} answers Stop to a re-entrant endless source") {
      val trigger = RxQueue[Int]()
      val other   = RxQueue[Int]()
      val emitted = AtomicInteger(0)
      val endless =
        new RxSource[Int]:
          override def parents: Seq[Rx[?]]    = Seq.empty
          override def add(ev: RxEvent): Unit = ()
          override def cancelNext(): Unit     = ()
          // Bounded, so that a regression fails instead of hanging
          override def next: Rx[RxEvent] = Rx.single {
            if emitted.incrementAndGet() < 10000 then
              OnNext(1)
            else
              OnCompletion
          }
      val seen = AtomicInteger(0)
      RxRunner.run(join(trigger.flatMap(_ => endless), other).take(5)) {
        case OnNext(v) =>
          seen.incrementAndGet()
          if v == -1 then
            trigger.put(1)
        case _ =>
      }
      other.put(-1)
      seen.get shouldBe 5
      (emitted.get < 100) shouldBe true
    }

    test(s"${name} reports an exception on a queued value before a queued failure") {
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val p       = Probe(
        join,
        {
          case OnNext(1) =>
            entered.countDown()
            await(release)
            RxResult.Continue
          case OnNext(2) =>
            throw ThrownInHook()
          case ev =>
            answer(ev)
        }
      )
      val t = daemon(p.a.put(1))
      await(entered) shouldBe true
      val sender = daemon {
        p.b.put(2)
        p.b.add(OnFailure(IllegalStateException("bad")))
      }
      sender.join(10000)
      release.countDown()
      t.join(20000)
      p.seen shouldBe Seq("1", "2", "error thrown", "failure bad")
    }

    test(s"${name} never overlaps deliveries from several threads") {
      val n       = 2000
      val p       = Probe(join, answer)
      val threads = Seq(p.a, p.b)
        .zipWithIndex
        .map { (q, i) =>
          daemon {
            (0 until n).foreach(k => q.put(i * n + k))
            q.stop()
          }
        }
      threads.foreach(_.join(20000))
      threads.exists(_.isAlive) shouldBe false
      p.overlapped.get shouldBe false
      p.seen.size shouldBe n * 2 + 1
      p.seen.last shouldBe "completion"
      // Each source's values keep their order
      val values = p.seen.init.map(_.toInt)
      values.filter(_ < n) shouldBe (0 until n)
      values.filter(_ >= n) shouldBe (n until n * 2)
    }
  end for

  test("parFlatMap starts no queued value when the downstream stops at a queued error") {
    val started = ConcurrentLinkedQueue[Int]()
    val inputs  = RxQueue[Int]()
    val nested  = Map(1 -> RxQueue[Int](), 2 -> RxQueue[Int](), 3 -> RxQueue[Int]())
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    RxRunner().run(
      inputs.parFlatMap(2) { i =>
        started.add(i)
        nested(i)
      }
    ) {
      case OnNext(_) =>
        entered.countDown()
        await(release)
        RxResult.Continue
      case _ =>
        RxResult.Stop
    }
    Seq(1, 2, 3).foreach(inputs.put)
    val t = daemon(nested(1).put(1))
    await(entered) shouldBe true
    val sender = daemon {
      nested(2).add(OnError(IllegalStateException("bad")))
      nested(2).stop()
    }
    sender.join(10000)
    sender.isAlive shouldBe false
    release.countDown()
    t.join(20000)
    started.asScala.toSeq shouldBe Seq(1, 2)
  }

  test("a re-entrant event keeps its answer when a nested delivery drains it") {
    val Seq(a, b, c, d) = Seq.fill(4)(RxQueue[Int]())
    val entered         = CountDownLatch(1)
    val release         = CountDownLatch(1)
    val seen            = ConcurrentLinkedQueue[String]()
    RxRunner().run(RxParallel.merge(Seq(a, b, c, d))) { ev =>
      ev match
        case OnNext(v) =>
          seen.add(v.toString)
        case _ =>
          seen.add("end")
      ev match
        case OnNext(1) =>
          entered.countDown()
          await(release)
          // Drains 4 of the other thread first, whose delivery sends 3 and drains 2
          b.put(2)
        case OnNext(4) =>
          c.put(3)
        case _ =>
      answer(ev)
    }
    val t = daemon(a.put(1))
    await(entered) shouldBe true
    daemon(d.put(4)).join(10000)
    release.countDown()
    t.join(20000)
    t.isAlive shouldBe false
    Seq(b, c, d, a).zipWithIndex.foreach((q, i) => q.put(10 + i))
    Seq(a, b, c, d).foreach(_.stop())
    seen.asScala.toSeq shouldBe Seq("1", "4", "2", "3", "10", "11", "12", "13", "end")
  }

  test("parFlatMap drops every later event of a slot whose error is queued") {
    val nested  = Map(1 -> RxQueue[Int](), 2 -> RxQueue[Int]())
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val seen    = ConcurrentLinkedQueue[String]()
    RxRunner().run(Rx.fromSeq(Seq(1, 2)).parFlatMap(2)(nested)) { ev =>
      seen.add(
        ev match
          case OnNext(v) =>
            v.toString
          case OnError(e) =>
            e.getMessage
          case _: OnEnd =>
            "end"
      )
      if ev == OnNext(1) then
        entered.countDown()
        await(release)
      answer(ev)
    }
    val t = daemon(nested(1).put(1))
    await(entered) shouldBe true
    val sender = daemon {
      nested(2).add(OnError(IllegalStateException("first")))
      nested(2).add(OnError(IllegalStateException("second")))
      nested(2).add(OnFailure(IllegalStateException("third")))
    }
    sender.join(10000)
    sender.isAlive shouldBe false
    release.countDown()
    t.join(20000)
    nested(1).put(2)
    nested(1).stop()
    seen.asScala.toSeq shouldBe Seq("1", "first", "2", "end")
  }

  test("parFlatMap hands on the permit after a queued error") {
    val inputs  = RxQueue[Int]()
    val nested  = Map(1 -> RxQueue[Int](), 2 -> RxQueue[Int](), 3 -> RxQueue[Int]())
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val ended   = CountDownLatch(1)
    val seen    = ConcurrentLinkedQueue[String]()
    RxRunner().run(inputs.parFlatMap(2)(nested)) {
      case OnNext(v) =>
        seen.add(v.toString)
        if v == 1 then
          entered.countDown()
          await(release)
        RxResult.Continue
      case ev =>
        seen.add(ev.getClass.getSimpleName.stripSuffix("$"))
        if ev == OnCompletion then
          ended.countDown()
        answer(ev)
    }
    Seq(1, 2, 3).foreach(inputs.put)
    val t = daemon(nested(1).put(1))
    await(entered) shouldBe true
    nested(3).put(3)
    val sender = daemon {
      nested(2).add(OnError(IllegalStateException("bad")))
      nested(2).put(2)
    }
    sender.join(10000)
    sender.isAlive shouldBe false
    release.countDown()
    t.join(20000)
    Seq(nested(1), nested(3), inputs).foreach(_.stop())
    // The input was paused, so a pool thread reads its end
    await(ended) shouldBe true
    seen.asScala.toSeq shouldBe Seq("1", "OnError", "3", "OnCompletion")
  }

  // --- Stress: chains of parallel steps that start from each other's value, end, or error ---

  private class StepFailed extends Exception("step failed", null, false, false)

  // A step on the scheduler, with a little work so that steps finish in varying order
  private def step(v: Int): Rx[Int] = Rx.single {
    var x = v
    var i = 0
    while i < (v & 7) * 50 do
      x = x * 31 + i
      i += 1
    if x == Int.MinValue then
      throw StepFailed()
    v
  }

  private def failing: Rx[Int] = Rx.exception[Int](StepFailed())

  private def sum(rx: Rx[Int]): Rx[Int] = rx.scan(0)(_ + _).lastOption.toRx.map(_.sum)

  private def join(kind: Int, steps: Seq[Rx[Int]]): Rx[Int] =
    kind match
      case 0 =>
        RxParallel.parSequenceN(3)(steps).map(_.sum)
      case 1 =>
        sum(Rx.fromSeq(steps).parFlatMap(3)(RxParallel.forked(_)))
      case _ =>
        sum(RxParallel.merge(steps.map(RxParallel.forked(_))))

  // A parallel load and its result: None if it fails
  private def load(random: Random, depth: Int): (Rx[Int], Option[Int]) =
    val steps = (0 until 4).map { _ =>
      if depth > 0 && random.nextInt(3) == 0 then
        chain(random, depth - 1)
      else if random.nextInt(8) == 0 then
        (failing, None)
      else
        val v = random.nextInt(100)
        (step(v), Some(v))
    }
    val result =
      if steps.forall(_._2.isDefined) then
        Some(steps.map(_._2.get).sum)
      else
        None
    (join(random.nextInt(3), steps.map(_._1)), result)

  private def chain(random: Random, depth: Int): (Rx[Int], Option[Int]) = (0 until 3).foldLeft[
    (Rx[Int], Option[Int])
  ]((Rx.single(0), Some(0))) { case ((rx, result), _) =>
    val (next, nextResult) = load(random, depth)
    // Recover from the next step only, or from any step so far: then the recovery also cancels
    // the steps before it
    val (fallback, fallbackResult) = load(random, 0)
    random.nextInt(5) match
      case 0 =>
        (rx.flatMap(_ => next), result.flatMap(_ => nextResult))
      case 1 =>
        val recovered = next.recover { case _: StepFailed =>
          7
        }
        (rx.flatMap(_ => recovered), result.map(_ => nextResult.getOrElse(7)))
      case 2 =>
        val recovered = next.recoverWith { case _: StepFailed =>
          fallback
        }
        (rx.flatMap(_ => recovered), result.flatMap(_ => nextResult.orElse(fallbackResult)))
      case 3 =>
        val recovered = rx
          .flatMap(_ => next)
          .recoverWith { case _: StepFailed =>
            fallback
          }
        (recovered, result.flatMap(_ => nextResult).orElse(fallbackResult))
      case _ =>
        val recovered = rx
          .flatMap(_ => next)
          .recover { case _: StepFailed =>
            7
          }
        (recovered, result.flatMap(_ => nextResult).orElse(Some(7)))
    end match
  }

  private val stressRounds =
    if isScalaNative then
      300
    else
      10000

  test("sequential and nested parallel steps finish with their results") {
    val failed      = AtomicReference[String](null)
    val outstanding = java.util.concurrent.Semaphore(16)
    val ended       = CountDownLatch(stressRounds)
    val deadline    = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
    (0 until stressRounds).foreach { seed =>
      if outstanding.tryAcquire(math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
      then
        val (rx, expected) = chain(Random(seed), 2)
        // Start each round on the scheduler, as a server would
        RxScheduler
          .default
          .execute(() =>
            RxRunner.runOnce(rx) { ev =>
              val actual =
                ev match
                  case OnNext(v) =>
                    Some(v)
                  case _: OnEnd =>
                    ev match
                      case OnFailure(_: StepFailed) =>
                        None
                      case other =>
                        failed.compareAndSet(null, s"seed ${seed}: unexpected ${other}")
                        None
              if actual != expected then
                failed.compareAndSet(null, s"seed ${seed}: ${actual} instead of ${expected}")
              outstanding.release()
              ended.countDown()
            }
          )
    }
    val inTime = ended.await(math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
    s"${ended.getCount} unfinished" shouldBe "0 unfinished"
    inTime shouldBe true
    Option(failed.get()) shouldBe None
  }

end RxFanInThreadTest
