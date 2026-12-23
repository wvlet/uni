package wvlet.uni.rx

import wvlet.uni.test.UniTest

import scala.concurrent.Promise
import scala.concurrent.ExecutionContext
import scala.util.Success

/**
  * A sink that closes its valve holds the sources back, and what it receives stays the same. The
  * sink never blocks, so this works on every platform.
  */
class RxPauseTest extends UniTest:

  private given ExecutionContext = ExecutionContext.parasitic

  /** Accepts `capacity` values at a time, until `drain` makes room again */
  private class Sink(rx: Rx[Any], capacity: Int):
    private val valve    = RxValve(null, body => body())
    private var room     = capacity
    private val events   = Seq.newBuilder[String]
    private var received = 0
    var ended            = false
    val subscription     =
      RxRunner.runCancelable(rx, valve) { _ => ev =>
        ev match
          case OnNext(v) =>
            events += v.toString
            received += 1
            room -= 1
            if room <= 0 then
              valve.close()
          case OnCompletion =>
            ended = true
            events += "C"
          case OnFailure(e) =>
            ended = true
            events += s"E:${e.getMessage}"
      }

    def size: Int = received

    def drain(): Unit =
      room = capacity
      valve.open()
      valve.resume()

    def all(): Seq[String] =
      var n = 0
      while !ended && n < 1000 do
        n += 1
        drain()
      events.result()

  end Sink

  private class Closing[A](it: Iterator[A]) extends AutoCloseable:
    var closed                 = 0
    def values: Iterator[A]    = it
    override def close(): Unit = closed += 1

  private def values(events: Any*): Seq[String] = events.map(_.toString) :+ "C"

  test("an iterator is read only while the sink has room") {
    if isScalaJS then
      var read = 0
      val sink = Sink(
        Rx.fromIterator(
          Iterator
            .from(0)
            .map(i =>
              read += 1;
              i
            )
        ),
        3
      )
      read shouldBe 3
      sink.drain()
      read shouldBe 6
      sink.subscription.cancel
      sink.drain()
      read shouldBe 6
  }

  test("a cancel closes a paused resource at once, and only once") {
    val r    = Closing(Iterator.from(0))
    val sink = Sink(Rx.fromResource(r)(_.values), 2)
    sink.size shouldBe 2
    r.closed shouldBe 0
    sink.subscription.cancel
    r.closed shouldBe 1
    sink.drain()
    sink.subscription.cancel
    r.closed shouldBe 1
    sink.size shouldBe 2
  }

  // Streams of synchronous sources, whose paused output must be what a blocked thread would give
  private def nested(n: Int): Rx[Int]                            = Rx.fromSeq(Seq(n, n + 1, n + 2))
  private val streams: Seq[(String, () => Rx[Any], Seq[String])] =
    val both = values(10, 11, 12, 20, 21, 22)
    Seq(
      ("fromSeq", () => Rx.fromSeq(1 to 5), values(1, 2, 3, 4, 5)),
      ("empty", () => Rx.fromSeq(Seq.empty[Int]), values()),
      ("flatMap", () => Rx.fromSeq(Seq(10, 20)).flatMap(nested), both),
      ("transformRx", () => Rx.fromSeq(Seq(10, 20)).transformRx(t => nested(t.get)), both),
      ("concat", () => nested(10).concat(nested(20)), both),
      (
        "flatMap over concat of single values",
        () => Rx.single(10).concat(Rx.single(20)).flatMap(nested),
        both
      ),
      (
        "flatMap over concat with a variable",
        () => Rx.single(10).concat(Rx.variable(20).take(1)).flatMap(nested),
        both
      ),
      (
        "flatMap over merge of single values",
        () => Rx.single(10).merge(Rx.single(20)).flatMap(nested),
        both
      ),
      (
        "flatMap over recoverWith",
        () =>
          Rx.single(10)
            .concat(Rx.exception(Exception("x")))
            .recoverWith { case _ =>
              Rx.single(20)
            }
            .flatMap(nested),
        both
      ),
      (
        "nested flatMap",
        () =>
          Rx.fromSeq(Seq(0, 100))
            .flatMap(a => Rx.fromSeq(Seq(10, 20)).flatMap(b => Rx.fromSeq(Seq(a + b, a + b + 1)))),
        values(10, 11, 20, 21, 110, 111, 120, 121)
      ),
      ("parFlatMap", () => Rx.fromSeq(Seq(10, 20)).parFlatMap(1)(nested), both),
      (
        "flatMap over parFlatMap",
        () => Rx.fromSeq(Seq(10, 20)).parFlatMap(1)(i => Rx.single(i)).flatMap(nested),
        both
      ),
      (
        "parFlatMap over flatMap",
        () => Rx.fromSeq(Seq(10, 20)).flatMap(nested).parFlatMap(1)(i => Rx.single(i)),
        both
      ),
      ("take", () => Rx.fromSeq(Seq(10, 20)).flatMap(nested).take(4), values(10, 11, 12, 20)),
      ("timeout", () => Rx.fromSeq(Seq(10, 20)).flatMap(nested).timeout(60000), both),
      (
        "a queue",
        () =>
          val q = Rx.queue[Int]()
          Seq(10, 20).foreach(q.put)
          q.stop()
          q.flatMap(nested)
        ,
        both
      )
    )

  end streams

  for
    (name, rx, expected) <- streams
    capacity             <- Seq(1, 2, 3, 4, 100)
  do
    test(s"pausing keeps the output: ${name}, ${capacity} at a time") {
      Sink(rx(), capacity).all() shouldBe expected
    }

  test("pausing loses no value of random streams") {
    for seed <- 0 until 2000 do
      val random   = scala.util.Random(seed)
      val stream   = RxPauseRandomStreams.stream(random, 1 + random.nextInt(3))
      val capacity = 1 + random.nextInt(3)
      val received = Sink(stream.rx(), capacity).all()
      (seed, stream.name, received.sorted) shouldBe
        (seed, stream.name, values(stream.values*).sorted)
  }

  test("a failure of a resumed source reaches the sink") {
    val sink = Sink(
      Rx.fromSeq(1 to 2)
        .flatMap(_ => Rx.fromSeq(Seq(1, 2)).concat(Rx.exception(IllegalStateException("bad")))),
      1
    )
    sink.all() shouldBe Seq("1", "2", "E:bad")
  }

  test("a value that arrives while the nested stream is paused waits for it") {
    val v    = Rx.variable(10)
    val sink = Sink(v.flatMap(nested), 1)
    v := 20
    v.stop()
    sink.all() shouldBe values(10, 11, 12, 20, 21, 22)
  }

  test("a value replaces a nested stream that waits for an event") {
    val v    = Rx.variable(1)
    val live = Seq(Rx.variable(10), Rx.variable(20), Rx.variable(30))
    val sink = Sink(v.flatMap(live(_)), 100)
    v       := 2
    live(1) := 21
    live(2) := 31
    sink.size shouldBe 3
  }

  test("a merged source does not replace a paused nested stream") {
    for capacity <- 1 to 4 do
      val rx = Rx
        .fromSeq(Seq(1, 10))
        .merge(Rx.fromSeq(Seq(2, 20)))
        .flatMap(n =>
          if n < 10 then
            Rx.single(n)
          else
            nested(n)
        )
      val received = Sink(rx, capacity).all()
      received.sorted shouldBe values(1, 2, 10, 11, 12, 20, 21, 22).sorted
  }

  test("a queued value does not replace a paused nested stream") {
    val (q1, q2) = (Rx.queue[Int](), Rx.queue[Int]())
    val sink     = Sink(q1.merge(q2).flatMap(nested), 1)
    q1.put(10)
    q2.put(20)
    q1.stop()
    q2.stop()
    sink.all() shouldBe values(10, 11, 12, 20, 21, 22)
  }

  test("nested parFlatMaps run side by side under a valve") {
    var started = Set.empty[Int]
    val never   = Promise[Int]()
    Sink(
      Rx.fromSeq(1 to 4)
        .parFlatMap(4)(f =>
          Rx.fromSeq(Seq(f, f + 10))
            .parFlatMap(1) { c =>
              started += c
              Rx.future(never.future)
            }
        ),
      1
    )
    started shouldBe Set(1, 2, 3, 4)
  }

  test("a value replaces a stream that holds the slot of a nested parFlatMap") {
    val live = Rx.variable(5)
    val sink = Sink(
      Rx.fromSeq(Seq(1, 2)).flatMap(x => Rx.fromSeq(Seq(x)).parFlatMap(1)(_ => live)),
      100
    )
    sink.size shouldBe 2
    live := 6
    sink.size shouldBe 3
  }

  test("a source that ends while its value is being sent goes on to the next one") {
    val v    = Rx.variable(0)
    val sink = Sink(
      v.concat(Rx.single(2))
        .parFlatMap(2) { x =>
          if x == 1 then
            v.stop()
          Rx.single(x)
        },
      100
    )
    v := 1
    sink.all() shouldBe values(0, 1, 2)
  }

  test("an error does not lose the stream that it started") {
    val rx = Rx
      .single(1)
      .map[Int](_ => throw IllegalStateException("x"))
      .merge(Rx.single(20))
      .transformRx(t => nested(t.getOrElse(10)))
    Sink(rx, 1).all() shouldBe values(10, 11, 12, 20, 21, 22)
  }

  test("an input value does not cut off a paused recovery stream") {
    val rx = Rx
      .fromSeq(Seq(1, 2, 3))
      .map(i =>
        if i == 2 then
          throw IllegalStateException("x")
        else
          i
      )
      .recoverWith { case _: IllegalStateException =>
        nested(10)
      }
    Sink(rx, 1).all() shouldBe values(1, 10, 11, 12, 3)
  }

  test("parFlatMap reads its input only while a slot is free") {
    // Elsewhere a pool thread reads on: see RxPauseThreadTest
    if isScalaJS then
      val gates   = (0 until 6).map(_ => Promise[Int]())
      var started = Seq.empty[Int]
      var asked   = 0
      val seen    = Seq.newBuilder[Any]
      RxRunner.run(
        Rx.fromSeq(0 until 6)
          .map { i =>
            asked += 1
            i
          }
          .parFlatMap(2) { i =>
            started = started :+ i
            Rx.future(gates(i).future)
          }
      )(seen += _)
      asked shouldBe 2
      gates(1).complete(Success(1))
      asked shouldBe 3
      started shouldBe Seq(0, 1, 2)
      Seq(0, 2, 3, 4, 5).foreach(i => gates(i).complete(Success(i)))
      asked shouldBe 6
      seen.result().last shouldBe OnCompletion
      seen.result().size shouldBe 7
  }

  test("merged lists keep their own order and lose nothing") {
    for capacity <- Seq(1, 2, 3, 4, 100) do
      val received = Sink(nested(10).merge(nested(20)), capacity).all()
      received.filter(_.startsWith("1")) shouldBe Seq("10", "11", "12")
      received.filter(_.startsWith("2")) shouldBe Seq("20", "21", "22")
      received.last shouldBe "C"
      received.size shouldBe 7
  }

  test("merged queues take turns") {
    val (q1, q2) = (Rx.queue[Int](), Rx.queue[Int]())
    val sink     = Sink(q1.merge(q2), 1)
    (1 to 4).foreach(q1.put)
    (11 to 14).foreach(q2.put)
    q1.stop()
    q2.stop()
    sink.all() shouldBe values(1, 11, 2, 12, 3, 13, 4, 14)
  }

  test("parFlatMap queues the values of a source that can't wait") {
    val gates = (0 until 3).map(_ => Promise[Int]())
    val v     = Rx.variable(0)
    val seen  = Seq.newBuilder[Any]
    RxRunner.run(v.parFlatMap(1)(i => Rx.future(gates(i).future)))(seen += _)
    v := 1
    v := 2
    gates.zipWithIndex.foreach((g, i) => g.complete(Success(i)))
    seen.result() shouldBe Seq(OnNext(0), OnNext(1), OnNext(2))
  }

end RxPauseTest
