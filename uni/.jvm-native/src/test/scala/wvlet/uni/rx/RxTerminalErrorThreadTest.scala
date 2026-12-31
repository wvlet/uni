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
import scala.compiletime.testing.typeCheckErrors
import scala.jdk.CollectionConverters.*

/**
  * The end of a stream when its events come from several threads. Every wait has a timeout, so a
  * regression fails instead of hanging.
  */
class RxTerminalErrorThreadTest extends UniTest:

  private def await(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private def show(ev: RxEvent): String =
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

  private def bad = IllegalStateException("bad")

  // (operator, the event that ends it while a nested value is being delivered)
  private val ends: Seq[(String, (Rx[Int], Rx[Int]) => Rx[Int])] = Seq(
    "flatMap"     -> ((in, nested) => in.flatMap(_ => nested)),
    "transformRx" -> (
      (in, nested) =>
        in.transformRx[Int] { t =>
          if t.isFailure then
            throw bad
          nested
        }
    ),
    "recoverWith" -> (
      (in, nested) =>
        in.map(_ => throw IllegalArgumentException("skip"))
          .recoverWith { case _: IllegalArgumentException =>
            nested
          }
    )
  )

  for (name, op) <- ends do
    test(s"${name}: a value that another thread is delivering comes before the failure") {
      val input   = RxQueue[Int]()
      val nested  = RxQueue[Int]()
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      val seen    = ConcurrentLinkedQueue[String]()
      RxRunner().run(
        op(input, nested).map { x =>
          entered.countDown()
          await(release)
          x
        }
      ) { ev =>
        seen.add(show(ev))
        RxResult.Continue
      }
      input.put(1)
      val t = daemon(nested.put(5))
      await(entered) shouldBe true
      val failing = daemon(input.add(OnFailure(bad)))
      failing.join(10000)
      val blocked = failing.isAlive
      release.countDown()
      t.join(10000)
      blocked shouldBe false
      seen.asScala.toSeq shouldBe Seq("5", "failure bad")
    }

  test("timeout: releases a thread that is blocked while subscribing to the input") {
    given time: ManualTimeProvider                   = RxTimeProvider.manual()
    val inputs: Seq[RxBlockingQueue[Int] => Rx[Int]] = Seq(
      q => q,
      _.map(_ + 1),
      q => Rx.single(1).flatMap(_ => q),
      q => q.merge(RxQueue[Int]()),
      _.timeout(1000)
    )
    inputs.foreach { input =>
      val q    = RxBlockingQueue[Int]()
      val seen = ConcurrentLinkedQueue[String]()
      val t    = daemon {
        RxRunner().run(input(q).timeout(100)) { ev =>
          seen.add(show(ev))
          RxResult.Continue
        }
      }
      waitUntilBlocked(t)
      time.advance(100)
      t.join(5000)
      val released = !t.isAlive
      // Release the thread for the next case even when the timeout did not
      q.put(7)
      t.join(5000)
      seen.asScala.toSeq shouldBe Seq("failure timeout")
      released shouldBe true
    }
  }

  // Fails flatMap's input while another thread delivers the nested value 5 and waits in the handler,
  // then lets the handler go on with `react`
  private def whileDelivering(react: Cancelable => Unit): Seq[String] =
    val input   = RxQueue[Int]()
    val nested  = RxQueue[Int]()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val seen    = ConcurrentLinkedQueue[String]()
    var c       = Cancelable.empty
    c =
      RxRunner().run(input.flatMap(_ => nested)) { ev =>
        seen.add(show(ev))
        if ev == OnNext(5) then
          entered.countDown()
          await(release)
          react(c)
        RxResult.Stop
      }
    input.put(1)
    val t = daemon(nested.put(5))
    await(entered) shouldBe true
    val failing = daemon(input.add(OnFailure(bad)))
    failing.join(10000)
    failing.isAlive shouldBe false
    release.countDown()
    t.join(10000)
    seen.asScala.toSeq
  end whileDelivering

  test("a waiting failure is sent after a downstream Stop") {
    whileDelivering(_ => ()) shouldBe Seq("5", "failure bad")
  }

  test("a waiting failure is dropped by a cancel") {
    whileDelivering(_.cancel) shouldBe Seq("5")
  }

  test("a waiting failure is sent when the handler throws") {
    whileDelivering(_ => throw ThrownInHook()) shouldBe Seq("5", "failure bad")
  }

  test("a failure raised by the delivering thread does not wait") {
    val v    = Rx.variable(1)
    val w    = RxQueue[Int]()
    val seen = ConcurrentLinkedQueue[String]()
    RxRunner().run(v.flatMap(_ => w)) { ev =>
      seen.add(show(ev))
      if ev == OnNext(5) then
        v.setException(bad)
        seen.add("after")
      RxResult.Continue
    }
    w.put(5)
    seen.asScala.toSeq shouldBe Seq("5", "failure bad", "after")
  }

  for (name, op) <- ends do
    test(s"${name}: nothing follows an end that races with values") {
      val rounds =
        if isScalaNative then
          300
        else
          3000
      (0 until rounds).foreach { _ =>
        val input  = RxQueue[Int]()
        val nested = RxQueue[Int]()
        val seen   = ConcurrentLinkedQueue[String]()
        RxRunner().run(op(input, nested)) { ev =>
          seen.add(show(ev))
          RxResult.Continue
        }
        input.put(1)
        val start   = CountDownLatch(1)
        val threads = Seq(
          daemon {
            await(start)
            (0 until 20).foreach(nested.put)
          },
          daemon {
            await(start)
            input.add(OnFailure(bad))
          }
        )
        start.countDown()
        threads.foreach(_.join(10000))
        val events = seen.asScala.toSeq
        events.count(_ == "failure bad") shouldBe 1
        events.last shouldBe "failure bad"
      }
    }

  end for

  private def waitUntilBlocked(t: Thread): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while t.getState != Thread.State.WAITING && System.nanoTime() < deadline do
      Thread.sleep(1)

  test("timeout: wakes its own reader of a shared RxBlockingQueue, and takes no element") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val q                          = RxBlockingQueue[Int]()
    val seen                       = ConcurrentLinkedQueue[String]()
    val other                      = daemon(RxRunner.run(q)(ev => seen.add(show(ev))))
    waitUntilBlocked(other)
    val t = daemon(RxRunner.run(q.timeout(100))(ev => seen.add(show(ev))))
    waitUntilBlocked(t)
    time.advance(100)
    t.join(5000)
    t.isAlive shouldBe false
    q.put(7)
    q.stop()
    other.join(5000)
    other.isAlive shouldBe false
    seen.asScala.toSeq shouldBe Seq("failure timeout", "7", "completion")
  }

  test("timeout: an RxBlockingQueue gives every element, or ends, when they race") {
    val rounds =
      if isScalaNative then
        100
      else
        1000
    (0 until rounds).foreach { _ =>
      given time: ManualTimeProvider = RxTimeProvider.manual()
      val q                          = RxBlockingQueue[Int]()
      val seen                       = ConcurrentLinkedQueue[String]()
      val t     = daemon(RxRunner.run(q.timeout(100))(ev => seen.add(show(ev))))
      val timer = daemon(time.advance(100))
      q.put(1)
      q.stop()
      t.join(10000)
      timer.join(10000)
      t.isAlive shouldBe false
      // Nothing else was added to the queue, and no event comes twice
      seen.asScala.toSeq shouldMatch {
        case Seq("1", "completion") =>
        case Seq("failure timeout") =>
      }
    }
  }

  test("RxBlockingQueue: next cannot be overridden, as the runner would not call it") {
    val errors = typeCheckErrors(
      "class Q extends RxBlockingQueue[Int] { override def next: Rx[RxEvent] = Rx.const(OnCompletion) }"
    )
    errors.size shouldBe 1
    errors.head.message shouldContain "cannot override final member method next"
    typeCheckErrors(
      "class Q extends RxBlockingQueue[Int] { override def add(ev: RxEvent): Unit = super.add(ev) }"
    ) shouldBe Nil
  }

  test("a custom blocking source is woken once by a timeout") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val events                     = java.util.concurrent.LinkedBlockingQueue[RxEvent]()
    val source                     =
      new RxSource[Int]:
        override def parents: Seq[Rx[?]]    = Seq.empty
        override def add(ev: RxEvent): Unit = events.add(ev)
        override def next: Rx[RxEvent]      = Rx.const(events.take())
    val t = daemon(RxRunner.run(source.timeout(100))(_ => ()))
    waitUntilBlocked(t)
    time.advance(100)
    t.join(5000)
    t.isAlive shouldBe false
    events.size shouldBe 0
  }

  test("timeout: an input sequence stops when the timeout wakes its nested reader") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val q                          = RxBlockingQueue[Int]()
    val calls                      = ConcurrentLinkedQueue[Int]()
    val t                          = daemon {
      val input = Rx
        .fromSeq(Seq(1, 2, 3))
        .flatMap { x =>
          calls.add(x)
          q
        }
      RxRunner.run(input.timeout(100))(_ => ())
    }
    waitUntilBlocked(t)
    time.advance(100)
    t.join(5000)
    t.isAlive shouldBe false
    calls.asScala.toSeq shouldBe Seq(1)
  }

  test("timeout: an input sequence is cancelled before its nested reader is woken") {
    // Repeated, as cancelling in an arbitrary order is right half of the time
    (1 to 20).foreach { _ =>
      given time: ManualTimeProvider = RxTimeProvider.manual()
      val calls                      = ConcurrentLinkedQueue[Int]()
      val done                       = CountDownLatch(1)
      // Its cancel returns only after the woken thread has gone as far as it can
      val nested =
        new RxSource[Int]:
          private val woken                   = CountDownLatch(1)
          override def parents: Seq[Rx[?]]    = Seq.empty
          override def add(ev: RxEvent): Unit = ()
          override def next: Rx[RxEvent]      =
            woken.await()
            Rx.const(OnCompletion)
          override def cancelNext(): Unit =
            woken.countDown()
            RxTerminalErrorThreadTest.this.await(done)
      val t = daemon {
        val input = Rx
          .fromSeq(Seq(1, 2, 3))
          .flatMap { x =>
            calls.add(x)
            nested
          }
        RxRunner.run(input.timeout(100))(_ => ())
        done.countDown()
      }
      waitUntilBlocked(t)
      time.advance(100)
      await(done) shouldBe true
      calls.asScala.toSeq shouldBe Seq(1)
    }
  }

end RxTerminalErrorThreadTest
