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

import wvlet.uni.test.*

import java.util.concurrent.TimeUnit
import scala.collection.mutable.ListBuffer

class RxResourceTest extends UniTest:

  /** A resource that logs its release */
  private class Fixture:
    val log = ListBuffer.empty[String]

    def resource(name: String): RxResource[String] =
      RxResource.make(Rx.single(name))(n => Rx.single(log += s"release ${n}": Unit))

    def run[A](rx: Rx[A]): Cancelable = RxRunner.run(rx)(ev => log += ev.toString)

  test("use releases the resource after the body succeeds") {
    val f = Fixture()
    f.run(f.resource("key").use(k => Rx.single(k)))
    f.log.toSeq shouldBe Seq("OnNext(key)", "release key", "OnCompletion")
  }

  test("use releases the resource even when the body fails") {
    var released = false
    for error <- RxResource
        .make(Rx.single("key"))(_ =>
          Rx.single {
            released = true
          }
        )
        .use { _ =>
          Rx.single(throw RuntimeException("boom"))
        }
        .recover { case e: RuntimeException =>
          e
        }
    yield
      error.getMessage shouldBe "boom"
      released shouldBe true
  }

  test("a failure in the release is attached to the body error as suppressed") {
    for error <- RxResource
        .make(Rx.single("key"))(_ =>
          Rx.single {
            throw RuntimeException("close failed")
          }
        )
        .use { _ =>
          Rx.single(throw RuntimeException("body failed"))
        }
        .recover { case e: RuntimeException =>
          e
        }
    yield
      error.getMessage shouldBe "body failed"
      error.getSuppressed.map(_.getMessage) shouldContain "close failed"
  }

  test("a release that fails with the body's exception keeps that exception") {
    val e = IllegalStateException("bad")
    for error <- RxResource
        .make(Rx.single("key"))(_ => Rx.exception(e))
        .use { _ =>
          Rx.single(throw e)
        }
        .recover { case e: IllegalStateException =>
          e
        }
    yield
      (error eq e) shouldBe true
      error.getSuppressed.toList shouldBe Nil
  }

  test("a release and a finalizer that fail with the same exception report it") {
    val e = IllegalStateException("bad")
    val f = Fixture()
    f.run(
      RxResource
        .make(Rx.single("key"))(_ => Rx.exception(e))
        .onFinalize(Rx.exception(e))
        .use(k => Rx.single(k))
    )
    f.log.toSeq shouldBe Seq("OnNext(key)", OnFailure(e).toString)
    e.getSuppressed.toList shouldBe Nil
  }

  test("onFinalize runs after the release") {
    val f = Fixture()
    f.run(f.resource("key").onFinalize(Rx.single(f.log += "finalize": Unit)).use(k => Rx.single(k)))
    f.log.toSeq shouldBe Seq("OnNext(key)", "release key", "finalize", "OnCompletion")
  }

  test("use releases once, after the last of several values") {
    val f = Fixture()
    f.run(f.resource("a").use(_ => Rx.fromSeq(1 to 3)))
    f.log.toSeq shouldBe Seq("OnNext(1)", "OnNext(2)", "OnNext(3)", "release a", "OnCompletion")
  }

  test("use releases after an empty body") {
    val f = Fixture()
    f.run(f.resource("a").use(_ => Rx.empty[Int]))
    f.log.toSeq shouldBe Seq("release a", "OnCompletion")
  }

  test("use releases once on cancel") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val f                          = Fixture()
    val c                          = f.run(f.resource("a").use(_ => Rx.timer(1, TimeUnit.HOURS)))
    f.log shouldBe empty
    c.cancel
    c.cancel
    f.log.toSeq shouldBe Seq("release a")
  }

  test("use releases when the body throws") {
    val f     = Fixture()
    val error = IllegalStateException("boom")
    f.run(f.resource("a").use[Int](_ => throw error))
    f.log.toSeq shouldBe Seq("release a", OnFailure(error).toString)
  }

  test("use releases when the subscriber wants no more values") {
    val f = Fixture()
    f.run(f.resource("a").use(_ => Rx.variable(1)).take(1))
    f.log.toSeq shouldBe Seq("OnNext(1)", "OnCompletion", "release a")
  }

  test("a cancel during a timeout releases the resource") {
    given time: ManualTimeProvider = RxTimeProvider.manual()
    val f                          = Fixture()
    f.run(
      f.resource("a")
        .use(_ => RxDeferred[Int]().get)
        .timeout(10)
        .recover { case _ =>
          "timed out"
        }
    )
    time.advance(10, TimeUnit.MILLISECONDS)
    f.log.toSeq shouldBe Seq("release a", "OnNext(timed out)", "OnCompletion")
  }

  test("a resource acquired after a cancel is released") {
    val f      = Fixture()
    var c      = Cancelable.empty
    val source = Rx.variable("a")
    c = f.run(
      RxResource
        .make(source.filter(_ == "b").tap(_ => c.cancel))(n =>
          Rx.single(f.log += s"release ${n}": Unit)
        )
        .use(n => Rx.single(n))
    )
    source := "b"
    f.log.toSeq shouldBe Seq("release b")
  }

  test("a failed acquire runs neither the body nor the release") {
    val f     = Fixture()
    val error = IllegalStateException("no")
    f.run(
      RxResource
        .make(Rx.exception[String](error))(_ => Rx.single(f.log += "release": Unit))
        .use(_ => Rx.single(f.log += "body": Unit))
    )
    f.log.toSeq shouldBe Seq(OnFailure(error).toString)
  }

  test("composed resources are released in reverse order") {
    val f     = Fixture()
    val a     = f.resource("a")
    val b     = f.resource("b")
    val cases = Seq(
      a.flatMap(_ => b).use(_ => Rx.fromSeq(1 to 2)),
      a.zip(b).use(_ => Rx.fromSeq(1 to 2)),
      a.use(_ => b.use(_ => Rx.fromSeq(1 to 2)))
    )
    cases.foreach { rx =>
      f.log.clear()
      f.run(rx)
      f.log.toSeq shouldBe Seq("OnNext(1)", "OnNext(2)", "release b", "release a", "OnCompletion")
    }
  }

  test("an outer resource waits for the asynchronous release of an inner one") {
    def check(body: Rx[Int], stop: Cancelable => Unit): Unit =
      val f     = Fixture()
      val gate  = RxDeferred[Unit]()
      val inner =
        RxResource.make(Rx.single("b"))(_ => gate.get.map(_ => f.log += "release b": Unit))
      val c = f.run(f.resource("a").flatMap(_ => inner).use(_ => body))
      stop(c)
      f.log.filter(_.startsWith("release")) shouldBe empty
      gate.complete(()).run()
      f.log.filter(_.startsWith("release")).toSeq shouldBe Seq("release b", "release a")

    check(RxDeferred[Int]().get, _.cancel)
    check(Rx.single(1), _ => ())
    check(Rx.single(1).map(_ => throw IllegalStateException("stop")), _ => ())
  }

  test("the end of the stream waits for an asynchronous release") {
    val f    = Fixture()
    val gate = RxDeferred[Unit]()
    f.run(RxResource.make(Rx.single("a"))(_ => gate.get).use(n => Rx.single(n)))
    f.log.toSeq shouldBe Seq("OnNext(a)")
    gate.complete(()).run()
    f.log.toSeq shouldBe Seq("OnNext(a)", "OnCompletion")
  }

  test("every finalizer runs, also after an empty or a failed cleanup") {
    val f = Fixture()
    f.run(
      RxResource
        .make(Rx.single("a"))(_ => Rx.empty)
        .onFinalize(Rx.single(f.log += "first": Unit))
        .onFinalize(Rx.exception(IllegalStateException("bad")))
        .use(n => Rx.single(n))
    )
    f.log.size shouldBe 3
    f.log.take(2).toSeq shouldBe Seq("OnNext(a)", "first")
    f.log.last shouldContain "bad"
  }

  test("a subscriber that throws gets its error and an end") {
    val bodies = Seq[Rx[Int]](
      Rx.single(1),
      Rx.fromSeq(1 to 3),
      Rx.fromIterator(Iterator(1, 2)),
      RxResource.pure(0).use(_ => Rx.fromSeq(1 to 3))
    )
    bodies.foreach { body =>
      val f     = Fixture()
      val error = IllegalStateException("bad")
      RxRunner.run(f.resource("a").use(_ => body)) {
        case OnNext(_) =>
          throw error
        case other =>
          f.log += other.toString
      }
      f.log.sorted.toSeq shouldBe Seq(OnFailure(error).toString, "release a")
      f.log.clear()
      intercept[IllegalStateException] {
        f.resource("a").use(_ => body).run(_ => throw error)
      } shouldBe error
      f.log.toSeq shouldBe Seq("release a")
    }
  }

  test("run throws a failure as it does without the resource") {
    val f                                        = Fixture()
    val error                                    = IllegalStateException("bad")
    def thrownBy(rx: Rx[Int]): Option[Throwable] =
      try
        rx.run()
        None
      catch
        case e: IllegalStateException =>
          Some(e)

    thrownBy(f.resource("a").use(_ => Rx.exception[Int](error))) shouldBe Some(error)
    thrownBy(f.resource("a").use[Int](_ => throw error)) shouldBe Some(error)
    f.log.toSeq shouldBe Seq("release a", "release a")
    thrownBy(
      RxResource.make(Rx.single("a"))(_ => Rx.exception(error)).use(_ => Rx.single(1))
    ) shouldBe Some(error)

    val throwing = Seq[Rx[Int]](
      Rx.single(1).map[Int](_ => throw error),
      Rx.fromSeq(1 to 3).map[Int](_ => throw error)
    )
    throwing.foreach { rx =>
      thrownBy(f.resource("a").use(_ => rx)) shouldBe thrownBy(rx)
    }
  }

  test("a stop releases an idle inner resource before the outer one") {
    val f    = Fixture()
    val idle = f.resource("b").use(_ => RxDeferred[Int]().get)
    val rx   = f.resource("a").use(_ => idle.merge(Rx.single(1)))
    f.run(rx.take(1))
    f.log.toSeq shouldBe Seq("OnNext(1)", "OnCompletion", "release b", "release a")
    f.log.clear()
    RxRunner.runOnce(rx)(ev => f.log += ev.toString)
    f.log.toSeq shouldBe Seq("OnNext(1)", "release b", "release a")
  }

  test("an iterator in the body is closed before the resource is released") {
    def check(start: Rx[Unit], go: () => Unit): Unit =
      val f = Fixture()
      f.run(
        f.resource("a")
          .use { _ =>
            start.flatMap(_ =>
              Rx.fromResource[AutoCloseable, Int](() => f.log += "close")(_ => Iterator(1, 2))
            )
          }
          .take(1)
      )
      go()
      f.log.toSeq shouldBe Seq("OnNext(1)", "OnCompletion", "close", "release a")

    check(Rx.single(()), () => ())
    val gate = RxDeferred[Unit]()
    check(gate.get, () => gate.complete(()).run(): Unit)
  }

end RxResourceTest
