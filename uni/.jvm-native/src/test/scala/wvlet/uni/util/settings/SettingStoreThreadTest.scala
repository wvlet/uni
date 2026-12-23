package wvlet.uni.util.settings

import wvlet.uni.rx.Cancelable
import wvlet.uni.test.UniTest

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*

/**
  * Stores that are written from several threads. Every wait has a timeout, so a deadlock fails
  * instead of hanging.
  */
class SettingStoreThreadTest extends UniTest:

  private def await(latch: CountDownLatch): Boolean = latch.await(10, TimeUnit.SECONDS)

  private def daemon(body: => Unit): Thread =
    val t = Thread(() => body)
    t.setDaemon(true)
    t.start()
    t

  private def joined(threads: Thread*): Unit =
    threads.foreach(_.join(10000))
    threads.count(_.isAlive) shouldBe 0

  /** Records what is saved, and fires a change event when the test asks */
  private class Backend extends InMemoryStoreBackend:
    val saved = ConcurrentLinkedQueue[Int]()
    @volatile
    private var onChange: () => Unit = () => ()

    override def watch(key: String)(onChange: () => Unit): Cancelable =
      this.onChange = onChange
      Cancelable.empty

    override def write(key: String, value: String): Unit =
      saved.add(size(value))
      super.write(key, value)

    def fireChange(): Unit              = onChange()
    def writeElsewhere(size: Int): Unit = super.write(
      "settings.json",
      s"""{"version":0,"state":{"fontSize":${size}}}"""
    )

    def stored: Int                     = size(read("settings.json").get)
    private def size(json: String): Int =
      "\"fontSize\":(\\d+)".r.findFirstMatchIn(json).get.group(1).toInt

  private def store(backend: Backend = Backend()): SettingStore[AppSettings] = SettingStore
    .of[AppSettings]
    .withBackend(backend)
    .withDefault(AppSettings(fontSize = 0))
    .withWatchChanges(true)
    .load()

  extension (s: SettingStore[AppSettings])
    private def size: Int              = s.get.fontSize
    private def write(size: Int): Unit = s.update(_.copy(fontSize = size))

  // Each writer runs in a delivery of its own store, and writes the other store there
  private def crossing(change: (SettingStore[AppSettings], Backend) => Unit): Unit =
    val backends = Seq(Backend(), Backend())
    val stores   = backends.map(store(_))
    val inside   = CountDownLatch(2)
    for (a, b) <- Seq((0, 1), (1, 0)) do
      val first = AtomicBoolean(true)
      stores(a).subscribe { s =>
        if s.fontSize == 1 && first.getAndSet(false) then
          inside.countDown()
          await(inside)
          stores(b).write(2)
      }
    joined((0 to 1).map(i => daemon(change(stores(i), backends(i))))*)
    stores.map(_.size) shouldBe Seq(2, 2)
    backends.map(_.stored) shouldBe Seq(2, 2)

  test("two stores whose subscribers write each other: update") {
    crossing((s, _) => s.write(1))
  }

  test("two stores whose subscribers write each other: reload") {
    crossing { (_, b) =>
      b.writeElsewhere(1)
      b.fireChange()
    }
  }

  test("two stores whose subscribers write each other: clear") {
    val stores = Seq(store(), store())
    stores.foreach(_.write(5))
    val inside = CountDownLatch(2)
    for (a, b) <- Seq((0, 1), (1, 0)) do
      stores(a).subscribe { s =>
        if s.fontSize == 0 then
          inside.countDown()
          await(inside)
          stores(b).write(2)
      }
    joined(stores.map(s => daemon(s.clear()))*)
    stores.map(_.size) shouldBe Seq(2, 2)
  }

  test("a join that delivers another thread's write, and a store that writes back") {
    val s1             = store()
    val s2             = store()
    val firstDelivered = CountDownLatch(1)
    val queued         = CountDownLatch(1)
    val insideS2       = CountDownLatch(1)
    s1.join(s2)
      .subscribe { (a, b) =>
        (a.fontSize, b.fontSize) match
          case (1, 0) =>
            firstDelivered.countDown()
            await(queued)
          case (1, 1) =>
            // The first thread delivers the event that the second one queued
            await(insideS2)
            s2.write(3)
          case _ =>
      }
    s2.subscribe { s =>
      if s.fontSize == 2 then
        insideS2.countDown()
        s1.write(10)
    }
    val a = daemon(s1.write(1))
    await(firstDelivered) shouldBe true
    val b = daemon {
      s2.write(1)
      queued.countDown()
      s2.write(2)
    }
    joined(a, b)
    s1.size shouldBe 10
    s2.size shouldBe 3
  }

  test("saves follow the order of updates") {
    val backend = Backend()
    val s       = store(backend)
    s.subscribe(_ => Thread.`yield`())
    joined(
      (1 to 4).map(_ =>
        daemon((1 to 250).foreach(_ => s.update(x => x.copy(fontSize = x.fontSize + 1))))
      )*
    )
    s.size shouldBe 1000
    backend.saved.asScala.toList shouldBe (1 to 1000).toList
  }

  test("a write saves before it returns, while another thread delivers") {
    val backend   = Backend()
    val s         = store(backend)
    val delivered = CountDownLatch(1)
    val release   = CountDownLatch(1)
    s.subscribe { x =>
      if x.fontSize == 1 then
        delivered.countDown()
        await(release)
    }
    val a = daemon(s.write(1))
    await(delivered) shouldBe true
    val b = daemon(s.write(2))
    joined(b)
    s.size shouldBe 2
    backend.stored shouldBe 2

    // A reload doesn't wait for the delivery, either. A stale event must not revert the store
    val c = daemon(backend.fireChange())
    joined(c)
    s.size shouldBe 2
    val d = daemon {
      backend.writeElsewhere(3)
      backend.fireChange()
    }
    joined(d)
    s.size shouldBe 3
    release.countDown()
    joined(a)
    s.size shouldBe 3
    backend.saved.asScala.toList shouldBe List(1, 2)
  }

end SettingStoreThreadTest
