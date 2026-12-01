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
import scala.util.Failure
import scala.util.Success

/**
  * Subscribers of a variable and of `Rx.future` are called outside its lock, so variables whose
  * subscribers reach into each other cannot deadlock. Every wait has a timeout, so a regression
  * fails instead of hanging.
  */
class RxVarThreadTest extends UniTest:

  private def await(latch: CountDownLatch): Boolean = latch.await(20, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private class Probe(val v: RxVar[Option[Int]]):
    // Another subscription to the same variable, which the other thread cancels
    val idle: Cancelable = v.foreachEvent(_ => ())

  private class Trigger(
      val name: String,
      val create: () => RxVar[Option[Int]],
      val fire: (RxVar[Option[Int]], RxEvent => Unit) => Unit
  )

  private val failure = IllegalStateException("bad")

  private def plain(): RxVar[Option[Int]]  = RxVar(None)
  private def future(): RxVar[Option[Int]] = FutureVar[Int]()

  // Subscribe first, ignore the current value, and then cause an event
  private def thenDo(
      cause: RxVar[Option[Int]] => Unit
  )(v: RxVar[Option[Int]], hook: RxEvent => Unit): Unit =
    val armed = AtomicBoolean(false)
    v.foreachEvent { ev =>
      if armed.get() then
        hook(ev)
    }
    armed.set(true)
    cause(v)

  private def complete(r: scala.util.Try[Int])(v: RxVar[Option[Int]]): Unit =
    v match
      case f: FutureVar[?] =>
        f.asInstanceOf[FutureVar[Int]].complete(r)
      case _ =>
        throw IllegalArgumentException("not a future")

  private val triggers = Seq(
    Trigger("subscription", plain, (v, hook) => v.foreachEvent(hook)),
    Trigger("write", plain, thenDo(_ := Some(1))),
    Trigger(
      "write of an input",
      plain,
      thenDo { v =>
        Rx.computed(v)(identity).foreachEvent(_ => ())
        v := Some(1)
      }
    ),
    Trigger("stop", plain, thenDo(_.stop())),
    Trigger("failure", plain, thenDo(_.setException(failure))),
    Trigger("future's value", future, thenDo(complete(Success(1)))),
    Trigger("future's failure", future, thenDo(complete(Failure(failure)))),
    Trigger(
      "completed future",
      future,
      (v, hook) =>
        complete(Success(1))(v)
        v.foreachEvent(hook)
    )
  )

  private val reactions: Seq[(String, Probe => Unit)] = Seq(
    "subscribing" -> (p => p.v.foreachEvent(_ => ())),
    "writing"     -> (_.v.forceSet(Some(2))),
    "stopping"    -> (_.v.stop()),
    "cancelling"  -> (_.idle.cancel)
  )

  for
    trigger             <- triggers
    (reaction, reactTo) <- reactions
  do
    test(s"${reaction} during a delivery of another variable does not deadlock: ${trigger.name}") {
      // Two variables deliver at the same time, and each subscriber reaches into the other
      val both   = CountDownLatch(2)
      val done   = CountDownLatch(2)
      val probes = Vector.fill(2)(Probe(trigger.create()))
      for i <- 0 to 1 do
        val first = AtomicBoolean(true)
        daemon {
          trigger.fire(
            probes(i).v,
            _ =>
              if first.compareAndSet(true, false) then
                both.countDown()
                if await(both) then
                  reactTo(probes(1 - i))
                  done.countDown()
          )
        }
      await(done) shouldBe true
    }

  end for

  /** Records the events as text. Once armed, the next event blocks until `release` */
  private class Recorder(var blocking: Boolean = false):
    val entered          = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val events   = ConcurrentLinkedQueue[String]()

    def release(): Unit   = released.countDown()
    def seen: Seq[String] = events.asScala.toSeq

    val effect: RxEvent => Unit =
      ev =>
        events.add(
          ev match
            case OnNext(v) =>
              v.toString
            case OnError(e) =>
              s"error ${e.getMessage}"
            case OnFailure(e) =>
              s"failure ${e.getMessage}"
            case OnCompletion =>
              "done"
        )
        if blocking then
          blocking = false
          entered.countDown()
          await(released) shouldBe true

  end Recorder

  private def joined(t: Thread): Unit =
    t.join(20000)
    t.isAlive shouldBe false

  for computed <- Seq(false, true) do
    val kind =
      if computed then
        " of an input of a computed"
      else
        ""

    def variable(): RxVar[Int] =
      val v = Rx.variable(0)
      if computed then
        Rx.computed(v)(identity).foreachEvent(_ => ())
      v

    test(s"the delivering thread sends only the latest of the writes made meanwhile${kind}") {
      val v  = variable()
      val r1 = Recorder()
      val r2 = Recorder()
      v.foreachEvent(r1.effect)
      v.foreachEvent(r2.effect)
      r1.blocking = true
      val t = daemon(v := 1)
      await(r1.entered) shouldBe true
      v := 2
      v := 3
      v.get shouldBe 3
      // Not while r1 is running, on any subscriber
      r1.seen shouldBe Seq("0", "1")
      r1.release()
      joined(t)
      r1.seen shouldBe Seq("0", "1", "3")
      r2.seen.head shouldBe "0"
      r2.seen.last shouldBe "3"
      r2.seen shouldBe r2.seen.distinct
    }

    test(s"a forced write left to the delivering thread is sent${kind}") {
      val v = variable()
      val r = Recorder()
      v.foreachEvent(r.effect)
      r.blocking = true
      val t = daemon(v := 1)
      await(r.entered) shouldBe true
      v.forceSet(1)
      r.release()
      joined(t)
      r.seen shouldBe Seq("0", "1", "1")
    }

    test(s"a forced write that the delivering thread picks up early is sent${kind}") {
      val v     = variable()
      val first = Recorder()
      val r     = Recorder()
      v.foreachEvent(first.effect)
      v.foreachEvent(r.effect)
      first.blocking = true
      val t = daemon(v := 1)
      await(first.entered) shouldBe true
      v.forceSet(0)
      first.release()
      joined(t)
      first.seen shouldBe Seq("0", "1", "0")
      // With a computed, the value 1 is skipped. Without one, it arrives first
      r.seen.size >= 2 shouldBe true
      r.seen.last shouldBe "0"
    }

    test(s"merged writes back to the same value are not repeated${kind}") {
      val v = variable()
      val r = Recorder()
      v.foreachEvent(r.effect)
      r.blocking = true
      val t = daemon(v := 1)
      await(r.entered) shouldBe true
      v := 2
      v := 1
      r.release()
      joined(t)
      r.seen shouldBe Seq("0", "1")
    }

    test(s"an end left to the delivering thread follows the value${kind}") {
      val v = variable()
      val r = Recorder()
      v.foreachEvent(r.effect)
      r.blocking = true
      val t = daemon(v := 1)
      await(r.entered) shouldBe true
      v := 2
      v.stop()
      r.release()
      joined(t)
      r.seen shouldBe Seq("0", "1", "2", "done")
    }

    test(s"a subscription gets the state at once while another thread delivers${kind}") {
      val v  = variable()
      val r1 = Recorder()
      v.foreachEvent(r1.effect)
      r1.blocking = true
      val t = daemon(v := 1)
      await(r1.entered) shouldBe true
      v := 2
      val r2 = Recorder()
      v.foreachEvent(r2.effect)
      r2.seen shouldBe Seq("2")
      r1.release()
      joined(t)
      r2.seen shouldBe Seq("2")
      v := 3
      r2.seen shouldBe Seq("2", "3")
    }

    test(s"a subscriber cancelled while another thread delivers gets nothing more${kind}") {
      val v  = variable()
      val r1 = Recorder()
      val r2 = Recorder()
      val c1 = v.foreachEvent(r1.effect)
      val c2 = v.foreachEvent(r2.effect)
      r1.blocking = true
      val t = daemon(v := 1)
      await(r1.entered) shouldBe true
      v := 2
      c1.cancel
      c2.cancel
      r1.release()
      joined(t)
      r1.seen shouldBe Seq("0", "1")
      r2.seen shouldBe Seq("0")
    }

    test(s"events that arrive while a subscription starts follow the state${kind}") {
      val v     = variable()
      val other = Recorder()
      v.foreachEvent(other.effect)
      val r = Recorder(blocking = true)
      val t = daemon(v.foreachEvent(r.effect))
      await(r.entered) shouldBe true
      v := 1
      v := 2
      v.stop()
      // Another subscriber doesn't wait
      other.seen shouldBe Seq("0", "1", "2", "done")
      r.seen shouldBe Seq("0")
      r.release()
      joined(t)
      r.seen shouldBe Seq("0", "2", "done")
    }

  end for

  test("a computed subscribed after stop returned isn't ended by it") {
    val v = Rx.variable(0)
    val r = Recorder()
    v.foreachEvent(r.effect)
    r.blocking = true
    val t = daemon(v := 1)
    await(r.entered) shouldBe true
    v.stop()
    val c = Recorder()
    Rx.computed(v)(identity).foreachEvent(c.effect)
    r.release()
    joined(t)
    v := 2
    c.seen shouldBe Seq("1", "2")
  }

  test("stop by another thread follows a value that a starting subscription missed") {
    val v = Rx.variable(0)
    val r = Recorder(blocking = true)
    val t = daemon(v.foreachEvent(r.effect))
    await(r.entered) shouldBe true
    val last = Recorder()
    v.foreachEvent(last.effect)
    last.blocking = true
    val w = daemon(v := 1)
    await(last.entered) shouldBe true
    v.stop()
    r.release()
    joined(t)
    last.release()
    joined(w)
    r.seen shouldBe Seq("0", "1", "done")
  }

  test("a future that completes while a subscription starts") {
    for (result, expected) <- Seq(
        Success(1)       -> Seq("None", "Some(1)", "done"),
        Failure(failure) -> Seq("None", "failure bad")
      )
    do
      val f = FutureVar[Int]()
      val r = Recorder(blocking = true)
      val t = daemon(f.foreachEvent(r.effect))
      await(r.entered) shouldBe true
      f.complete(result)
      r.release()
      joined(t)
      r.seen shouldBe expected
  }

  test("a subscription that starts between a future's value and its end gets the value first") {
    val f     = FutureVar[Int]()
    val first = Recorder()
    f.foreachEvent(first.effect)
    val r = Recorder(blocking = true)
    val t = daemon(f.foreachEvent(r.effect))
    await(r.entered) shouldBe true
    // Subscribed last, so its value is sent after the starting subscription was skipped
    val last = Recorder()
    f.foreachEvent(last.effect)
    last.blocking = true
    val c = daemon(f.complete(Success(1)))
    await(last.entered) shouldBe true
    r.release()
    joined(t)
    last.release()
    joined(c)
    Seq(first, r, last).foreach(_.seen shouldBe Seq("None", "Some(1)", "done"))
  }

  test("a subscriber that cancels itself at a late value gets no end") {
    val v       = Rx.variable(0)
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val seen    = ConcurrentLinkedQueue[RxEvent]()
    val idle    = AtomicReference(Cancelable.empty)
    val first   = AtomicBoolean(true)
    val second  = Recorder()
    val t       = daemon {
      idle.set(
        v.foreachEvent { ev =>
          seen.add(ev)
          if first.compareAndSet(true, false) then
            started.countDown()
            await(release) shouldBe true
          else if ev == OnNext(1) then
            idle.get().cancel
        }
      )
    }
    await(started) shouldBe true
    v.foreachEvent(second.effect)
    second.blocking = true
    val w = daemon(v := 1)
    await(second.entered) shouldBe true
    v.stop()
    release.countDown()
    joined(t)
    second.release()
    joined(w)
    seen.asScala.toSeq shouldBe Seq(OnNext(0), OnNext(1))
  }

  test("a subscription whose missed events throw is not left registered") {
    val v       = Rx.variable(0)
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val seen    = ConcurrentLinkedQueue[RxEvent]()
    val thrown  = AtomicReference[Throwable](null)
    val t       = daemon {
      try
        v.foreachEvent { ev =>
          seen.add(ev)
          if ev == OnNext(0) then
            started.countDown()
            await(release) shouldBe true
          else
            throw RxStateException("misuse")
        }
      catch
        case e: Throwable =>
          thrown.set(e)
    }
    await(started) shouldBe true
    v := 1
    release.countDown()
    joined(t)
    thrown.get() shouldMatch { case _: RxStateException =>
    }
    v := 2
    seen.asScala.toSeq shouldBe Seq(OnNext(0), OnNext(1))
  }

  // Run the bodies at the same time, and fail if they don't finish
  private def race(bodies: (() => Unit)*): Unit =
    val start  = CountDownLatch(1)
    val failed = AtomicReference[Throwable](null)
    val ts     = bodies.map { b =>
      daemon {
        start.await()
        try
          b()
        catch
          case e: Throwable =>
            failed.set(e)
      }
    }
    start.countDown()
    ts.foreach(joined)
    failed.get() shouldBe null

  test("racing subscriptions get each event of a future once") {
    for i <- 0 until 2000 do
      val f  = FutureVar[Int]()
      val rs = Seq.fill(3)(Recorder())
      race((() => f.complete(Success(i))) +: rs.map(r => () => f.foreachEvent(r.effect): Unit)*)
      rs.foreach { r =>
        r.seen.dropWhile(_ == "None") shouldBe Seq(s"Some(${i})", "done")
      }
  }

  test("concurrent writes: no overlap, no repeat, and the last value arrives") {
    for _ <- 0 until 300 do
      val v       = Rx.variable("")
      val active  = AtomicInteger(0)
      val overlap = AtomicInteger(0)
      val seen    = ConcurrentLinkedQueue[String]()
      val late    = ConcurrentLinkedQueue[String]()
      v.foreachEvent { _ =>
        if active.incrementAndGet() != 1 then
          overlap.incrementAndGet()
        active.decrementAndGet()
      }
      v.foreachEvent {
        case OnNext(x) =>
          if active.incrementAndGet() != 1 then
            overlap.incrementAndGet()
          seen.add(x.toString)
          active.decrementAndGet()
        case _ =>
      }
      race(
        () => (1 to 50).foreach(i => v := s"a${i}"),
        () => (1 to 50).foreach(i => v := s"b${i}"),
        () => (1 to 20).foreach(_ => v.foreachEvent(_ => ()).cancel),
        () =>
          v.foreachEvent {
            case OnNext(x) =>
              late.add(x.toString)
            case _ =>
          }
      )
      overlap.get() shouldBe 0
      for events <- Seq(seen.asScala.toSeq, late.asScala.toSeq) do
        events.last shouldBe v.get
        events shouldBe events.distinct
        for w <- Seq("a", "b") do
          val ns = events.filter(_.startsWith(w)).map(_.drop(1).toInt)
          ns shouldBe ns.sorted
  }

  test("a join of one variable ends on the last value after concurrent writes") {
    for _ <- 0 until 300 do
      val v = Rx.variable(0)
      @volatile
      var last: Any = null
      v.join(v.map(-_)).runContinuously(x => last = x)
      race(() => (1 to 50).foreach(v := _), () => (51 to 100).foreach(v := _))
      last shouldBe (v.get, -v.get)
  }

  test("a throwing subscriber doesn't keep the ownership") {
    val v = Rx.variable(0)
    val r = Recorder()
    v.foreachEvent { ev =>
      if ev == OnNext(1) then
        throw IllegalStateException("bad")
    }
    v.foreachEvent(r.effect)
    joined(daemon(v := 1))
    v := 2
    r.seen shouldBe Seq("0", "1", "2")
  }

end RxVarThreadTest
