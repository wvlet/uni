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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Random

/**
  * join and zip whose inputs emit from several threads: events don't overlap, and downstream code
  * runs outside the operator's lock, so operators that reach into each other cannot deadlock. Every
  * wait has a timeout, so a regression fails instead of hanging.
  */
class RxJoinThreadTest extends UniTest:

  private type Op = (Rx[Int], Rx[Int]) => Rx[(Int, Int)]

  private val ops: Seq[(String, Op)] = Seq("join" -> (_.join(_)), "zip" -> (_.zip(_)))

  private def await(latch: CountDownLatch): Boolean = latch.await(20, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private def joined(t: Thread): Unit =
    t.join(20000)
    t.isAlive shouldBe false

  // Run the body on another thread, and fail if it doesn't return
  private def aside(body: => Unit): Unit =
    val failure = AtomicReference[Throwable](null)
    joined(
      daemon {
        try
          body
        catch
          case e: Throwable =>
            failure.set(e)
      }
    )
    Option(failure.get()) shouldBe None

  // A source that sends what `start` sends, and sees the answers
  private class Raw(start: (RxEvent => RxResult) => Unit, onCancel: () => Unit = () => ())
      extends RxVar[Int](0):
    override def foreachEvent[U](effect: RxEvent => U): Cancelable =
      start { ev =>
        effect(ev) match
          case r: RxResult =>
            r
          case _ =>
            RxResult.Continue
      }
      Cancelable(onCancel)

  private def bad: Throwable = IllegalStateException("bad")

  private def answer(ev: RxEvent): RxResult =
    if ev.isInstanceOf[OnEnd] then
      RxResult.Stop
    else
      RxResult.Continue

  /** Records events once their handling ends, so an event that overlaps a later one comes after */
  private class Recorder(hook: RxEvent => RxResult):
    private val events = ConcurrentLinkedQueue[String]()
    private val busy   = AtomicInteger(0)
    private val owner  = AtomicReference[Thread](null)
    val overlapped     = AtomicBoolean(false)

    val effect: RxEvent => RxResult =
      ev =>
        val me = Thread.currentThread()
        // A nested event of the same thread is not an overlap
        val nested = owner.get() eq me
        if !nested then
          if busy.incrementAndGet() > 1 then
            overlapped.set(true)
          owner.set(me)
        try
          val r = hook(ev)
          events.add(
            ev match
              case OnNext(v) =>
                v.toString
              case OnError(e) =>
                s"error ${e.getMessage}"
              case OnFailure(e) =>
                s"failure ${e.getMessage}"
              case OnCompletion =>
                "completion"
          )
          r
        finally
          if !nested then
            owner.set(null)
            busy.decrementAndGet()

    def seen: Seq[String] = events.asScala.toSeq

  end Recorder

  private class Probe(op: Op, hook: RxEvent => RxResult):
    val a                        = RxQueue[Int]()
    val b                        = RxQueue[Int]()
    val recorder                 = Recorder(hook)
    val subscription: Cancelable = RxRunner().run(op(a, b))(recorder.effect)
    def seen: Seq[String]        = recorder.seen

  // Block in the event that `blocked` selects
  private class Gate(blocked: RxEvent => Boolean):
    val entered                 = CountDownLatch(1)
    private val released        = CountDownLatch(1)
    def release(): Unit         = released.countDown()
    def pass(ev: RxEvent): Unit =
      if entered.getCount > 0 && blocked(ev) then
        entered.countDown()
        await(released)

  for (name, op) <- ops do

    /**
      * Deliver (1,10) on a thread, run `body` while the delivery is blocked, and then let it return
      * `result`. `hook` handles the other events
      */
    def whileDelivering(
        result: => RxResult = RxResult.Continue,
        hook: RxEvent => RxResult = answer
    )(body: Probe => Unit): Probe =
      val gate = Gate(_ == OnNext((1, 10)))
      val p    = Probe(
        op,
        ev =>
          gate.pass(ev)
          if ev == OnNext((1, 10)) then
            result
          else
            hook(ev)
      )
      p.b.put(10)
      val t = daemon(p.a.put(1))
      try
        await(gate.entered) shouldBe true
        aside(body(p))
      finally
        gate.release()
      joined(t)
      p.recorder.overlapped.get shouldBe false
      p

    test(s"${name} delivers an error of another thread after the pair") {
      whileDelivering()(_.b.add(OnError(bad))).seen shouldBe Seq("(1,10)", "error bad")
    }

    test(s"${name} delivers a failure of another thread after the pair, and nothing after it") {
      val p =
        whileDelivering() { p =>
          p.b.add(OnFailure(bad))
          p.b.put(11)
        }
      p.a.put(2)
      p.seen shouldBe Seq("(1,10)", "failure bad")
    }

    test(s"${name} delivers a completion of another thread after the pair") {
      val p = whileDelivering()(_.b.stop())
      p.a.put(2)
      p.a.stop()
      val rest =
        if name == "join" then
          Seq("(2,10)")
        else
          Nil
      p.seen shouldBe Seq("(1,10)") ++ rest ++ Seq("completion")
    }

    test(s"${name} keeps the other thread's values in order") {
      val p =
        whileDelivering() { p =>
          p.b.put(11)
          p.b.put(12)
        }
      p.a.put(2)
      p.a.put(3)
      p.seen shouldBe (
        if name == "join" then
          Seq("(1,10)", "(1,11)", "(1,12)", "(2,12)", "(3,12)")
        else
          Seq("(1,10)", "(2,11)", "(3,12)")
      )
    }

    test(s"${name} goes on after a downstream Stop") {
      // Variables ignore a Stop, and queues don't
      val gate = Gate(_ == OnNext((1, 10)))
      val r    = Recorder { ev =>
        gate.pass(ev)
        if ev == OnNext((1, 10)) then
          RxResult.Stop
        else
          answer(ev)
      }
      val a = Rx.variable(0)
      val b = RxQueue[Int]()
      RxRunner().run(op(a.filter(_ > 0), b))(r.effect)
      b.put(10)
      val t = daemon(a := 1)
      await(gate.entered) shouldBe true
      aside(b.put(11))
      gate.release()
      joined(t)
      a := 2
      r.seen shouldBe (
        if name == "join" then
          Seq("(1,10)", "(1,11)", "(2,11)")
        else
          Seq("(1,10)", "(2,11)")
      )
    }

    test(s"${name} drops the waiting events and later ones at a cancel") {
      val p =
        whileDelivering() { p =>
          p.b.put(11)
          p.subscription.cancel
        }
      p.a.put(2)
      p.b.put(12)
      p.seen shouldBe Seq("(1,10)")
    }

    test(s"${name} goes on after the downstream throws") {
      val p = whileDelivering(throw IllegalStateException("thrown"))(_.b.put(11))
      // The queue's source reports the exception as an OnError of `a`, until `a` sends a value
      p.a.put(2)
      p.b.put(12)
      p.seen.contains("error thrown") shouldBe true
      p.seen.contains("(2,11)") shouldBe true
    }

    test(s"${name} reports an exception that a failure of another thread overtook") {
      whileDelivering(throw IllegalStateException("thrown"))(_.b.add(OnFailure(bad))).seen shouldBe
        Seq("failure bad")
    }

    test(s"${name} sends nothing after an end that throws for another thread") {
      val p =
        whileDelivering(hook = _ => throw IllegalStateException("thrown")) { p =>
          p.b.add(OnFailure(bad))
        }
      p.a.put(2)
      p.seen shouldBe Seq("(1,10)")
    }

    test(s"${name} completes once when ends race from two threads") {
      (0 until 300).foreach { _ =>
        val p       = Probe(op, answer)
        val barrier = CyclicBarrier(2)
        p.a.put(1)
        val threads = Seq(p.a, p.b).map { q =>
          daemon {
            barrier.await(20, TimeUnit.SECONDS)
            if q eq p.b then
              q.put(10)
            q.stop()
          }
        }
        threads.foreach(joined)
        p.seen shouldBe Seq("(1,10)", "completion")
      }
    }

    test(s"${name} ends once, last, when a failure races values") {
      (0 until 300).foreach { _ =>
        val p       = Probe(op, answer)
        val barrier = CyclicBarrier(2)
        val threads = Seq(
          daemon {
            barrier.await(20, TimeUnit.SECONDS)
            (0 until 20).foreach(p.a.put)
          },
          daemon {
            barrier.await(20, TimeUnit.SECONDS)
            (0 until 10).foreach(p.b.put)
            p.b.add(OnFailure(bad))
          }
        )
        threads.foreach(joined)
        p.recorder.overlapped.get shouldBe false
        p.seen.count(_ == "failure bad") shouldBe 1
        p.seen.last shouldBe "failure bad"
      }
    }

    test(s"${name} delivers a re-entrant event before it returns, after the queued ones") {
      val other      = AtomicReference[Probe](null)
      val after      = AtomicReference[Seq[String]](Nil)
      val gate       = Gate(_ == OnNext((1, 10)))
      val c          = RxQueue[Int]()
      val merged: Op = (a, b) => op(a, b.merge(c))
      val p          = Probe(
        merged,
        ev =>
          gate.pass(ev)
          if ev == OnNext((1, 10)) then
            c.put(12)
            after.set(other.get().seen)
          answer(ev)
      )
      other.set(p)
      p.b.put(10)
      val t = daemon(p.a.put(1))
      await(gate.entered) shouldBe true
      aside(p.b.put(11))
      gate.release()
      joined(t)
      val nested =
        if name == "join" then
          Seq("(1,11)", "(1,12)")
        else
          Nil
      after.get() shouldBe nested
      p.seen shouldBe nested :+ "(1,10)"
      p.recorder.overlapped.get shouldBe false
    }

    test(s"${name} answers Stop to the input whose queued event was answered Stop") {
      val gate = Gate(_ == OnNext((1, 0)))
      val a    = RxQueue[Int]()
      // The stream sends to `op` from this thread, and records its answers
      val sink    = AtomicReference[Int => RxResult](null)
      val answers = ConcurrentLinkedQueue[Boolean]()
      val b       = Raw { effect =>
        sink.set(v => effect(OnNext(v)))
      }
      a.put(1)
      if name == "zip" then
        a.put(2)
        a.put(3)
      RxRunner().run(op(a, b)) { ev =>
        gate.pass(ev)
        ev match
          case OnNext((_, 1)) =>
            RxResult.Stop
          case _ =>
            RxResult.Continue
      }
      val t = daemon(sink.get()(0))
      await(gate.entered) shouldBe true
      aside {
        answers.add(sink.get()(1).toContinue)
      }
      gate.release()
      joined(t)
      answers.add(sink.get()(2).toContinue)
      answers.add(sink.get()(3).toContinue)
      answers.asScala.toSeq shouldBe Seq(true, false, true)
    }

    test(s"${name} loses nothing under stress") {
      val rounds =
        if isScalaNative then
          30
        else
          300
      val n = 300
      (0 until rounds).foreach { _ =>
        val p       = Probe(op, answer)
        val barrier = CyclicBarrier(2)
        val threads = Seq(p.a, p.b).map { q =>
          daemon {
            barrier.await(20, TimeUnit.SECONDS)
            (0 until n).foreach(q.put)
            q.stop()
          }
        }
        threads.foreach(joined)
        p.recorder.overlapped.get shouldBe false
        p.seen.last shouldBe "completion"
        val pairs = p.seen.init
        if name == "zip" then
          pairs shouldBe (0 until n).map(i => (i, i).toString)
        else
          pairs.last shouldBe (n - 1, n - 1).toString
          pairs.distinct.size shouldBe pairs.size
      }
    }

    test(s"${name} of two variables ends on their last values") {
      (0 until 300).foreach { _ =>
        val a = Rx.variable(-1)
        val b = Rx.variable(-1)
        val r = Recorder(answer)
        RxRunner().run(op(a, b))(r.effect)
        val barrier = CyclicBarrier(2)
        val threads = Seq(a, b).map { v =>
          daemon {
            barrier.await(20, TimeUnit.SECONDS)
            (0 until 50).foreach(i => v := i)
          }
        }
        threads.foreach(joined)
        r.overlapped.get shouldBe false
        r.seen.last shouldBe "(49,49)"
        if name == "zip" then
          r.seen shouldBe (-1 until 50).map(i => (i, i).toString)
      }
    }

    test(s"${name} does not overlap the subscription with a write of the shared variable") {
      val v    = Rx.variable(0)
      val gate = Gate(_ == OnNext((0, 0)))
      val r    = Recorder { ev =>
        gate.pass(ev)
        answer(ev)
      }
      val t = daemon {
        RxRunner().run(op(v, v.map(_ * 10)))(r.effect)
      }
      await(gate.entered) shouldBe true
      aside(v := 1)
      gate.release()
      joined(t)
      r.overlapped.get shouldBe false
      r.seen.head shouldBe "(0,0)"
      r.seen.last shouldBe "(1,10)"
    }

    test(s"${name} handles inputs that end or fail while being subscribed from another thread") {
      // Another thread owns the delivery when the subscription ends
      val gate        = Gate(_ == OnNext((1, 10)))
      val a           = RxQueue[Int]()
      val subscribing = CountDownLatch(1)
      val helper      = AtomicReference[Thread](null)
      val b           = Raw { effect =>
        val t = daemon {
          effect(OnNext(10))
          ()
        }
        helper.set(t)
        await(gate.entered)
        // Waits behind the pair that the other thread is delivering
        effect(OnFailure(bad))
        subscribing.countDown()
      }
      a.put(1)
      val r = Recorder { ev =>
        gate.pass(ev)
        answer(ev)
      }
      val t = daemon {
        RxRunner().run(op(a, b))(r.effect)
      }
      await(subscribing) shouldBe true
      joined(t)
      gate.release()
      joined(helper.get())
      r.seen shouldBe Seq("(1,10)", "failure bad")
    }

    // --- Two operators that reach into each other ---

    class Pair(
        wrap: Rx[(Int, Int)] => Rx[(Int, Int)],
        hook: (Int, RxEvent, Pair) => RxResult,
        val id: Int
    ):
      val a    = Rx.variable(0)
      val b    = Rx.variable(0)
      val late = RxQueue[Int]()
      val idle = RxRunner().run(op(a, b))(answer)
      // Armed once subscribed
      val armed        = AtomicBoolean(false)
      val subscription =
        RxRunner().run(wrap(op(a, b.merge(late)))) { ev =>
          if armed.get() then
            hook(id, ev, this)
          else
            answer(ev)
        }

    val wraps: Seq[(String, Rx[(Int, Int)] => Rx[(Int, Int)])] = Seq(
      "directly"        -> (x => x),
      "through merge"   -> (x => x.merge(Rx.empty[(Int, Int)])),
      "through flatMap" -> (x => x.flatMap(v => Rx.single(v))),
      "through join"    -> (x => x.join(Rx.single(0)).map(_._1))
    )

    val reactions: Seq[(String, Pair => Unit)] = Seq(
      "writing"     -> (_.b.forceSet(5)),
      "subscribing" -> (p => RxRunner().run(op(p.a, p.b))(answer)),
      "cancelling"  -> (_.subscription.cancel),
      "failing"     -> (_.b.setException(bad)),
      "stopping"    -> (_.a.stop())
    )

    val triggers: Seq[(String, Pair => Unit)] = Seq(
      "value" -> { p =>
        p.a := 1
        p.late.put(1)
        p.b := 1
      },
      "error"      -> (_.late.add(OnError(bad))),
      "failure"    -> (_.late.add(OnFailure(bad))),
      "completion" -> { p =>
        p.late.stop()
        p.b.stop()
        p.a.stop()
      }
    )

    for
      (path, wrap)        <- wraps
      (trigger, fire)     <- triggers
      (reaction, reactTo) <- reactions
      throws              <- Seq(false, true)
    do
      val suffix =
        if throws then
          ", and throwing"
        else
          ""
      test(s"${name} ${path}: ${reaction} from another's ${trigger} does not deadlock${suffix}") {
        val both                                   = CountDownLatch(2)
        val done                                   = CountDownLatch(2)
        val others                                 = AtomicReference[Vector[Pair]](Vector.empty)
        val firsts                                 = Vector.fill(2)(AtomicBoolean(true))
        val hook: (Int, RxEvent, Pair) => RxResult =
          (id, ev, _) =>
            if firsts(id).compareAndSet(true, false) then
              both.countDown()
              if await(both) then
                reactTo(others.get()(1 - id))
                done.countDown()
              if throws then
                throw IllegalStateException("thrown")
            answer(ev)
        val pairs = Vector.tabulate(2)(i => Pair(wrap, hook, i))
        others.set(pairs)
        pairs.foreach(_.armed.set(true))
        val threads = pairs.map { p =>
          daemon {
            try
              fire(p)
            catch
              case _: IllegalStateException =>
          }
        }
        await(done) shouldBe true
        threads.foreach(joined)
      }
    end for

    test(s"${name}: cyclic writes of two operators finish under stress") {
      val rounds =
        if isScalaNative then
          20
        else
          200
      (0 until rounds).foreach { round =>
        val vars = Vector.fill(2)(Rx.variable(0))
        val subs =
          Vector.tabulate(2) { i =>
            val random = Random(round * 2 + i)
            val rx     = op(vars(i), vars(1 - i).map(_ + 1))
            RxRunner().run(
              if round % 2 == 0 then
                rx
              else
                rx.flatMap(x => Rx.single(x).merge(Rx.single(x)))
            ) {
              case OnNext((x: Int, _)) if x > 0 && x < 100 =>
                vars(1 - i).update(v => math.max(v, x + random.nextInt(2)))
                if random.nextInt(16) == 0 then
                  throw IllegalStateException("thrown")
                RxResult.Continue
              case ev =>
                answer(ev)
            }
          }
        val threads = vars.map { v =>
          daemon {
            (1 to 60).foreach { i =>
              try
                v.update(x => math.max(x, i))
              catch
                case _: IllegalStateException =>
            }
          }
        }
        threads.foreach(joined)
        subs.foreach(_.cancel)
      }
    }
  end for

  // Inputs driven directly: they show the answers and exceptions, and ignore a cancel
  private class RawProbe(op: Op, hook: RxEvent => RxResult, onCancel: () => Unit = () => ()):
    private val sinks = Vector.fill(2)(AtomicReference[RxEvent => RxResult](null))
    private val raws  = sinks.map(s => Raw(s.set(_), onCancel))
    val gate          = Gate(_ == OnNext((1, 10)))
    val recorder      = Recorder { ev =>
      gate.pass(ev)
      hook(ev)
    }

    val subscription: Cancelable = RxRunner().run(op(raws(0), raws(1)))(recorder.effect)
    def a(ev: RxEvent): RxResult = sinks(0).get()(ev)
    def b(ev: RxEvent): RxResult = sinks(1).get()(ev)
    def seen: Seq[String]        = recorder.seen
    val thrown                   = AtomicReference[Throwable](null)

    // Run the body while `a` delivers (1,10) on another thread
    def whileDelivering(body: => Unit): Unit =
      b(OnNext(10))
      val t = daemon {
        try
          a(OnNext(1))
        catch
          case e: Throwable =>
            thrown.set(e)
      }
      try
        await(gate.entered) shouldBe true
        aside(body)
      finally
        gate.release()
      joined(t)

  end RawProbe

  for (name, op) <- ops do
    test(s"${name} keeps an exception on another thread's error from the delivering source") {
      val p = RawProbe(
        op,
        {
          case _: OnError =>
            throw IllegalStateException("thrown")
          case ev =>
            answer(ev)
        }
      )
      p.whileDelivering(p.b(OnError(bad)))
      Option(p.thrown.get()) shouldBe None
      p.seen shouldBe Seq("(1,10)")
      // The ownership is released
      p.b(OnNext(11))
      p.a(OnNext(2))
      p.seen.contains("(2,11)") shouldBe true
    }

    test(s"${name} closes when a failure is accepted") {
      val p       = RawProbe(op, answer)
      var answers = Seq.empty[Boolean]
      p.whileDelivering {
        answers = Seq(p.b(OnFailure(bad)), p.b(OnNext(11)), p.b(OnFailure(bad))).map(_.toContinue)
      }
      answers shouldBe Seq(false, false, false)
      p.seen shouldBe Seq("(1,10)", "failure bad")
    }

    test(s"${name} leaves no gap after a cancel dropped a value") {
      val p                 = RawProbe(op, answer)
      var dropped: RxResult = RxResult.Continue
      p.whileDelivering {
        p.subscription.cancel
        dropped = p.b(OnNext(20))
      }
      dropped shouldBe RxResult.Stop
      p.a(OnNext(2)) shouldBe RxResult.Stop
      p.b(OnNext(30))
      p.seen shouldBe Seq("(1,10)")
    }

    test(s"${name} reports an owner's exception if an end was delivered before it could be sent") {
      val p = RawProbe(
        op,
        {
          case OnNext((1, 10)) =>
            throw IllegalStateException("thrown")
          case ev =>
            answer(ev)
        }
      )
      p.whileDelivering(p.b(OnFailure(bad)))
      Option(p.thrown.get()) shouldBe None
      p.seen shouldBe Seq("failure bad")
    }

    test(s"${name} reports a nested exception that a waiting failure overtook") {
      val probe   = AtomicReference[RawProbe](null)
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val nested  = AtomicReference[Option[RxResult]](None)
      val p       = RawProbe(
        op,
        {
          case OnNext((1, 10)) =>
            // Another re-entrant event, whose handler throws while a failure waits
            nested.set(Some(probe.get().b(OnError(bad))))
            RxResult.Continue
          case _: OnError =>
            entered.countDown()
            await(release)
            throw IllegalStateException("thrown")
          case ev =>
            answer(ev)
        }
      )
      probe.set(p)
      p.gate.release()
      p.b(OnNext(10))
      val t = daemon(p.a(OnNext(1)): Unit)
      await(entered) shouldBe true
      aside(p.b(OnFailure(bad)): Unit)
      release.countDown()
      joined(t)
      nested.get() shouldBe Some(RxResult.Stop)
      p.seen shouldBe Seq("(1,10)", "failure bad")
    }

    test(s"${name} reports an exception after a nested event drained an end") {
      val probe = AtomicReference[RawProbe](null)
      val p     = RawProbe(
        op,
        {
          case OnNext((1, 10)) =>
            probe.get().a(OnNext(2))
            throw IllegalStateException("thrown")
          case ev =>
            answer(ev)
        }
      )
      probe.set(p)
      val end =
        if name == "zip" then
          OnCompletion
        else
          OnFailure(bad)
      p.whileDelivering(p.b(end): Unit)
      Option(p.thrown.get()) shouldBe None
      p.seen shouldBe (
        if name == "zip" then
          Seq("completion")
        else
          Seq("failure bad")
      )
    }

    test(s"${name} rethrows an owner's exception after releasing the ownership") {
      val p = RawProbe(
        op,
        {
          case OnNext((1, 10)) =>
            throw IllegalStateException("thrown")
          case ev =>
            answer(ev)
        }
      )
      p.whileDelivering(p.b(OnNext(11)))
      Option(p.thrown.get()).map(_.getMessage) shouldBe Some("thrown")
      aside(p.a(OnNext(2)): Unit)
      p.seen.last shouldBe "(2,11)"
    }

    test(s"${name} cancels its inputs outside the lock") {
      // The cancel of an input waits for another thread that sends to the operator
      val probe    = AtomicReference[RawProbe](null)
      val returned = AtomicInteger(0)
      val p        = RawProbe(
        op,
        answer,
        () =>
          val sent = CountDownLatch(1)
          daemon {
            probe.get().b(OnNext(11))
            sent.countDown()
          }
          if await(sent) then
            returned.incrementAndGet()
      )
      probe.set(p)
      aside(p.subscription.cancel)
      returned.get shouldBe 2
    }

    test(s"${name} subscribes its inputs outside the lock") {
      val returned = AtomicBoolean(false)
      val b        = Raw { effect =>
        val sent = CountDownLatch(1)
        daemon {
          effect(OnNext(10))
          sent.countDown()
        }
        returned.set(await(sent))
      }
      aside(RxRunner().run(op(Rx.variable(1), b))(answer): Unit)
      returned.get shouldBe true
    }
  end for

  test("zip sends no error after a completion that throws for another thread") {
    val p = RawProbe(
      _.zip(_),
      {
        case OnCompletion =>
          throw IllegalStateException("thrown")
        case ev =>
          answer(ev)
      }
    )
    p.a(OnNext(0))
    p.b(OnNext(0))
    p.whileDelivering {
      p.b(OnNext(11))
      p.b(OnCompletion)
    }
    p.seen shouldBe Seq("(0,0)", "(1,10)")
    val q = RawProbe(
      _.zip(_),
      {
        case OnCompletion =>
          throw IllegalStateException("thrown")
        case ev =>
          answer(ev)
      }
    )
    // `a` has completed, and the last pair comes from another thread while (1,10) is delivered
    q.a(OnNext(1))
    q.a(OnNext(2))
    q.a(OnCompletion)
    val t = daemon(q.b(OnNext(10)): Unit)
    await(q.gate.entered) shouldBe true
    aside(q.b(OnNext(11)): Unit)
    q.gate.release()
    joined(t)
    q.seen shouldBe Seq("(1,10)", "(2,11)")
  }

  test("pairs of zip do not overlap when one input emits on two threads") {
    // A flatMap input may deliver from its previous and its current nested stream at once
    val gate   = Gate(_ == OnNext((1, 10)))
    val a      = RxQueue[Int]()
    val first  = RxQueue[Int]()
    val second = RxQueue[Int]()
    val select = Rx.variable(0)
    Seq(1, 2, 3).foreach(a.put)
    val b = select.flatMap { i =>
      if i == 0 then
        first
      else
        second
    }
    val r = Recorder { ev =>
      gate.pass(ev)
      answer(ev)
    }
    RxRunner().run(a.zip(b))(r.effect)
    val t = daemon(first.put(10))
    await(gate.entered) shouldBe true
    aside {
      select := 1
      second.put(20)
    }
    gate.release()
    joined(t)
    second.put(30)
    r.overlapped.get shouldBe false
    r.seen shouldBe Seq("(1,10)", "(2,20)", "(3,30)")
  }

  test("an exception on another thread's value becomes an error, and later values still join") {
    val gate = Gate(_ == OnNext((1, 10)))
    val p    = Probe(
      _.join(_),
      ev =>
        gate.pass(ev)
        if ev == OnNext((1, 11)) then
          throw IllegalStateException("thrown")
        answer(ev)
    )
    p.b.put(10)
    val t = daemon(p.a.put(1))
    await(gate.entered) shouldBe true
    aside(p.b.put(11))
    gate.release()
    joined(t)
    p.a.put(2)
    p.seen shouldBe Seq("(1,10)", "error thrown", "(2,11)")
  }

end RxJoinThreadTest
