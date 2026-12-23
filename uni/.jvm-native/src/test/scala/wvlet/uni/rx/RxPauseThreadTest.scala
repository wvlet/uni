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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/** Sources that parFlatMap holds back, and that go on from other threads */
class RxPauseThreadTest extends UniTest:

  private val pool = Executors.newFixedThreadPool(
    4,
    (r: Runnable) =>
      val t = Thread(r, "slot-user")
      t.setDaemon(true)
      t
  )

  private given ec: ExecutionContext = ExecutionContext.fromExecutor(pool)

  private def await(latch: CountDownLatch): Unit = latch.await(20, TimeUnit.SECONDS) shouldBe true

  private def eventually(cond: => Boolean): Unit =
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while !cond && System.nanoTime() < deadline do
      Thread.sleep(1)
    cond shouldBe true

  /** Counts its reads and closes, and notices when they overlap */
  private class Feed(count: Int) extends AutoCloseable:
    val reads                      = AtomicInteger(0)
    val closes                     = AtomicInteger(0)
    val overlapped                 = AtomicBoolean(false)
    val readers                    = ConcurrentHashMap.newKeySet[String]()
    private val busy               = AtomicBoolean(false)
    private def use(body: => Unit) =
      if !busy.compareAndSet(false, true) then
        overlapped.set(true)
      body
      busy.set(false)

    def values: Iterator[Int] = Iterator
      .range(0, count)
      .map { i =>
        use {
          readers.add(Thread.currentThread().getName)
          reads.incrementAndGet()
        }
        i
      }

    override def close(): Unit = use(closes.incrementAndGet())

  end Feed

  private class Collector:
    val values                     = ConcurrentLinkedQueue[Any]()
    val ended                      = CountDownLatch(1)
    def effect: RxRunEvent => Unit =
      case OnNext(v) =>
        values.add(v)
      case _ =>
        ended.countDown()

  test("an iterator waits for a free slot, and is not read on the thread that frees it") {
    val feed  = Feed(5)
    val gates = (0 until 5).map(_ => Promise[Int]())
    val c     = Collector()
    RxRunner.run(Rx.fromResource(feed)(_.values).parFlatMap(2)(i => Rx.future(gates(i).future)))(
      c.effect
    )
    feed.reads.get() shouldBe 2
    (0 until 5).foreach { i =>
      Future(gates(i).success(i))
      eventually(feed.reads.get() == (i + 3).min(5))
    }
    await(c.ended)
    feed.readers.contains("slot-user") shouldBe false
    feed.closes.get() shouldBe 1
  }

  test("an iterator that starts after a resumed source is not read on that thread either") {
    val feed  = Feed(2)
    val gates = (0 until 4).map(_ => Promise[Int]())
    val c     = Collector()
    RxRunner.run(
      Rx.fromSeq(Seq(2, 3))
        .concat(Rx.fromResource(feed)(_.values))
        .parFlatMap(1)(i => Rx.future(gates(i).future))
    )(c.effect)
    Seq(2, 3, 0, 1).foreach(i => Future(gates(i).success(i)))
    await(c.ended)
    c.values.asScala.toSeq shouldBe Seq(2, 3, 0, 1)
    feed.readers.contains("slot-user") shouldBe false
  }

  test("nothing is lost or repeated when slots are freed from many threads") {
    val feed = Feed(5000)
    val c    = Collector()
    RxRunner.run(Rx.fromResource(feed)(_.values).parFlatMap(4)(i => Rx.future(Future(i))))(c.effect)
    await(c.ended)
    c.values.asScala.toSeq.map(_.asInstanceOf[Int]).sorted shouldBe (0 until 5000)
    feed.closes.get() shouldBe 1
    feed.overlapped.get() shouldBe false
  }

  test("a paused nested iterator is not replaced by the next outer value") {
    val c = Collector()
    RxRunner.run(
      Rx.fromSeq(0 until 100)
        .flatMap(i => Rx.fromIterator(Iterator.range(i * 20, i * 20 + 20)))
        .parFlatMap(3)(i => Rx.future(Future(i)))
    )(c.effect)
    await(c.ended)
    c.values.asScala.toSeq.map(_.asInstanceOf[Int]).sorted shouldBe (0 until 2000)
  }

  test("a paused nested list is not replaced while its first values are still being read") {
    for _ <- 0 until 50 do
      val c = Collector()
      RxRunner.run(
        Rx.fromSeq(0 until 100)
          .flatMap(i => Rx.fromSeq(i * 20 until i * 20 + 20))
          .parFlatMap(2)(i => Rx.future(Future(i)))
      )(c.effect)
      await(c.ended)
      c.values.asScala.toSeq.map(_.asInstanceOf[Int]).sorted shouldBe (0 until 2000)
  }

  test("a nested parFlatMap keeps its values when it goes on from a pool thread") {
    for _ <- 0 until 100 do
      val c = Collector()
      RxRunner.run(
        Rx.fromIterator(Iterator.range(0, 20))
          .flatMap { x =>
            Rx.fromSeq(Seq(x * 3))
              .concat(Rx.fromIterator(Iterator(x * 3 + 1, x * 3 + 2)))
              .parFlatMap(1)(y => Rx.single(y))
          }
          .parFlatMap(1)(i => Rx.future(Future(i)))
      )(c.effect)
      await(c.ended)
      c.values.asScala.toSeq shouldBe (0 until 60)
  }

  test("a nested parFlatMap that goes on after a freed slot is not replaced") {
    for _ <- 0 until 1000 do
      val c = Collector()
      RxRunner.run(
        Rx.fromSeq(0 until 10)
          .flatMap { x =>
            Rx.fromSeq(Seq(x * 6, x * 6 + 3)).parFlatMap(1)(y => Rx.fromSeq(y until y + 3))
          }
          .parFlatMap(2)(i => Rx.future(Future(i)))
      )(c.effect)
      await(c.ended)
      c.values.asScala.toSeq.map(_.asInstanceOf[Int]).sorted shouldBe (0 until 60)
  }

  test("no value of random streams is lost between threads") {
    for seed <- 0 until 5000 do
      val random      = scala.util.Random(seed)
      val stream      = RxPauseRandomStreams.stream(random, 1 + random.nextInt(3))
      val parallelism = 1 + random.nextInt(3)
      val c           = Collector()
      RxRunner.run(stream.rx().parFlatMap(parallelism)(i => Rx.future(Future(i))))(c.effect)
      await(c.ended)
      (seed, stream.name, c.values.asScala.toSeq.map(_.asInstanceOf[Int]).sorted) shouldBe
        (seed, stream.name, stream.values.sorted)
  }

  test("a source that blocks does not hold another source back") {
    val blocking = RxBlockingQueue[Int]()
    val live     = Rx.queue[Int]()
    val c        = Collector()
    blocking.put(-1)
    Future {
      RxRunner.run(live.merge(blocking).parFlatMap(1)(i => Rx.future(Future(i))))(c.effect)
    }
    eventually(c.values.contains(-1))
    (0 until 50).foreach(live.put)
    eventually(c.values.size == 51)
    live.stop()
    blocking.stop()
    await(c.ended)
  }

  test("a cancel closes a nested resource that paused while it was being subscribed") {
    val feeds = Seq(Feed(1), Feed(5))
    // The second never ends, so its slot stays taken
    val gates      = Seq.fill(2)(Promise[Int]())
    val subscribed = Promise[Cancelable]()
    // Subscribed after the resource, so the cancel comes before flatMap knows the nested stream
    def cancelNow(): Seq[Int] =
      scala.concurrent.Await.result(subscribed.future, 20.seconds).cancel
      Nil
    subscribed.success(
      RxRunner.run(
        Rx.fromSeq(0 until 2)
          .flatMap { i =>
            val file = Rx.fromResource(feeds(i))(_.values.map(_ => i))
            if i == 0 then
              file
            else
              file.merge(Rx.fromSeq(cancelNow()))
          }
          .parFlatMap(1)(i => Rx.future(gates(i).future))
      )(_ => ())
    )
    gates(0).success(0)
    eventually(feeds(1).closes.get() == 1)
  }

  test("a blocking queue is not read on the thread that frees a slot") {
    val q     = RxBlockingQueue[Int]()
    val gates = (0 until 2).map(_ => Promise[Int]())
    val c     = Collector()
    val run   = Future {
      RxRunner.run(q.parFlatMap(1)(i => Rx.future(gates(i).future)))(c.effect)
    }
    q.put(0)
    q.put(1)
    eventually(run.isCompleted)
    // The next read blocks. It must not hold the thread that completes the future
    val freed = CountDownLatch(2)
    gates
      .zipWithIndex
      .foreach { (g, i) =>
        Future {
          g.success(i)
          freed.countDown()
        }
      }
    await(freed)
    q.stop()
    await(c.ended)
  }

  test("a cancel that races a resume closes the resource once, and never during a read") {
    for round <- 0 until 300 do
      val feed = Feed(Int.MaxValue)
      val c    = Collector()
      val sub  =
        RxRunner.run(Rx.fromResource(feed)(_.values).parFlatMap(2)(i => Rx.future(Future(i))))(
          c.effect
        )
      if round % 3 == 0 then
        Thread.`yield`()
      sub.cancel
      eventually(feed.closes.get() == 1)
      feed.overlapped.get() shouldBe false
      feed.closes.get() shouldBe 1
  }

end RxPauseThreadTest
