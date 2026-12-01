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
import scala.concurrent.Future
import scala.util.Random

class RxComputedTest extends UniTest:

  private def record[A](rx: RxOps[A]): collection.mutable.ListBuffer[Any] =
    val out = collection.mutable.ListBuffer.empty[Any]
    RxRunner.runContinuously(rx) {
      case OnNext(v) =>
        out += v
      case OnError(e) =>
        out += s"error:${e.getMessage}"
      case OnFailure(e) =>
        out += s"failure:${e.getMessage}"
      case OnCompletion =>
        out += "done"
    }
    out

  test("a diamond emits one consistent value and runs each function once") {
    val a    = Rx.variable(1)
    var runs = 0
    val x    =
      Rx.computed(a) { v =>
        runs += 1
        v * 10
      }
    val sum = Rx.computed(a, x)(_ -> _)
    val o1  = record(sum)
    val o2  = record(x)
    a := 2
    o1.toList shouldBe List((1, 10), (2, 20))
    o2.toList shouldBe List(10, 20)
    runs shouldBe 2
    sum.get shouldBe (2, 20)
  }

  test("deep diamonds are checked once per node") {
    val a    = Rx.variable(1)
    var runs = 0
    val top  = (1 to 40).foldLeft[RxState[Int]](a) { (s, _) =>
      Rx.computed(s, s) { (x, y) =>
        runs += 1
        (x + y) % 1000
      }
    }
    val out = record(top)
    a := 2
    runs shouldBe 80
    out.size shouldBe 2
  }

  test("get works without a subscriber") {
    val a = Rx.variable(1)
    val c = Rx.computed(a)(_ + 1)
    c.get shouldBe 2
    a := 5
    c.get shouldBe 6
  }

  test("batch notifies once, and reads inside it are current") {
    val p   = Rx.variable("p1")
    val q   = Rx.variable("q1")
    val c   = Rx.computed(p, q)(_ + _)
    val out = record(c)
    val ps  = record(p)
    Rx.batch {
      p := "p2"
      Rx.batch(p := "p3")
      q := "q2"
      c.get shouldBe "p3q2"
      out.size shouldBe 1
    }
    out.toList shouldBe List("p1q1", "p3q2")
    ps.toList shouldBe List("p1", "p3")
  }

  test("a subscriber that joins inside a batch isn't left stale") {
    val a = Rx.variable(1)
    val o = Rx.batch {
      a := 2
      val o = record(a)
      a := 1
      o.toList shouldBe List(2)
      o
    }
    o.toList shouldBe List(2, 1)
  }

  test("a batch that restores a value notifies only when forced") {
    val a   = Rx.variable(1)
    val out = record(a)
    Rx.batch {
      a := 2
      a := 1
    }
    out.toList shouldBe List(1)
    Rx.batch(a.forceSet(1))
    out.toList shouldBe List(1, 1)
  }

  test("recover after an error, even to the same value") {
    val a   = Rx.variable(1)
    val c   = Rx.computed(a)(100 / _)
    val d   = Rx.computed(c)(_ + 1)
    val out = record(d)
    a := 0
    record(d).head.toString.startsWith("error") shouldBe true
    intercept[ArithmeticException](d.get)
    a := 1
    out.size shouldBe 3
    out.last shouldBe 101
  }

  test("misuse is thrown to the writer after the others are served") {
    val a   = Rx.variable(1)
    val b   = Rx.variable(1)
    val bad =
      Rx.computed(a)(x =>
        if x == 2 then
          b.get
        else
          x
      )
    val o1 = record(bad)
    val o2 = record(Rx.computed(a)(_ * 10))
    intercept[RxStateException](a := 2)
    o1.toList shouldBe List(1)
    o2.toList shouldBe List(10, 20)
    a := 3
    o1.toList shouldBe List(1, 3)
    val write =
      Rx.computed(a) { x =>
        b := x
        x
      }
    intercept[RxStateException](write.get)
    b.get shouldBe 1
    lazy val cycle: RxComputed[Int] = Rx.computed(a)(_ + cycle.get)
    intercept[RxStateException](cycle.get)
    // The guard is released afterwards
    b := 2
  }

  test("misuse reaches the writer through a nested subscription") {
    val a   = Rx.variable(1)
    val b   = Rx.variable(1)
    val bad =
      Rx.computed(a)(x =>
        if x == 2 then
          b.get
        else
          x
      )
    val out = record(a.flatMap(_ => bad))
    intercept[RxStateException](a := 2)
    a := 3
    out.toList shouldBe List(1, 3)
  }

  test("misuse doesn't keep the ends of other state from arriving") {
    for batched <- Seq(true, false) do
      val a   = Rx.variable(1)
      val b   = Rx.variable(1)
      val z   = Rx.variable(1)
      val bad = record(
        Rx.computed(a)(x =>
          if x == 2 then
            b.get
          else
            x
        )
      )
      val o2 = record(Rx.computed(a)(_ * 10))
      val o3 = record(z)
      if batched then
        intercept[RxStateException] {
          Rx.batch {
            a := 2
            a.stop()
            z.stop()
          }
        }
      else
        intercept[RxStateException](a := 2)
        intercept[RxStateException](a.stop())
        z.stop()
      bad.toList shouldBe List(1, "done")
      o2.toList shouldBe List(10, 20, "done")
      o3.toList shouldBe List(1, "done")
  }

  test("an input's lasting error is emitted once") {
    val a   = Rx.variable(0)
    val b   = Rx.variable(0)
    val out = record(Rx.computed(Rx.computed(a)(100 / _), b)(_ + _))
    b := 1
    b := 2
    out.size shouldBe 1
    a := 100
    out.last shouldBe 3
  }

  test("an exception in a batch keeps the writes") {
    val a   = Rx.variable(1)
    val out = record(a)
    intercept[IllegalArgumentException] {
      Rx.batch[Unit] {
        a := 2
        throw IllegalArgumentException("x")
      }
    }
    out.toList shouldBe List(1, 2)
    a := 3
    out.last shouldBe 3
  }

  test("a batch doesn't accept asynchronous work") {
    scala.compiletime.testing.typeChecks("Rx.batch(Rx.single(1))") shouldBe false
    scala.compiletime.testing.typeChecks("Rx.batch(Future.successful(1))") shouldBe false
    scala.compiletime.testing.typeChecks("val u: Unit = Rx.batch(Rx.single(1))") shouldBe false
    scala.compiletime.testing.typeChecks("Rx.batch(Rx.variable(1) := 2)") shouldBe true
  }

  test("an outer subscriber cancels an inner one on either kind of state") {
    for
      outerComputed <- Seq(true, false)
      innerComputed <- Seq(true, false)
      batched       <- Seq(true, false)
    do
      val sel                          = Rx.variable(Option("a"))
      val outer: RxOps[Option[String]] =
        if outerComputed then
          Rx.computed(sel)(identity)
        else
          sel
      val inner: RxOps[Option[String]] =
        if innerComputed then
          Rx.computed(sel)(identity)
        else
          sel
      val seen = collection.mutable.ListBuffer.empty[Option[String]]
      var c    = Cancelable.empty
      outer.runContinuously { v =>
        c.cancel
        if v.nonEmpty then
          c = inner.runContinuously(seen += _)
      }
      if batched then
        Rx.batch(sel := None)
      else
        sel := None
      seen.toList shouldBe List(Some("a"))
  }

  test("re-entrant writes don't deliver an older value last") {
    val a = Rx.variable(0)
    val c = Rx.computed(a)(identity)
    c.runContinuously(v =>
      if v == 1 then
        a := 2
    )
    val out = record(c)
    val own = record(a)
    a := 1
    out.last shouldBe 2
    own.last shouldBe 2
    Rx.batch(a := 1)
    out.last shouldBe 2
    own.last shouldBe 2
  }

  test("a subscriber that writes another variable during a batch's delivery") {
    val u = Rx.variable(0)
    val v = Rx.variable(0)
    u.runContinuously(x =>
      if x == 1 then
        v := 3
    )
    val out = record(v)
    Rx.batch {
      u := 1
      v := 2
    }
    out.toList shouldBe List(0, 3)
  }

  test("completion, failure, and cancel") {
    val a  = Rx.variable(1)
    val b  = Rx.variable(1)
    val c  = Rx.computed(a, b)(_ + _)
    val o1 = record(c)
    a.stop()
    o1.toList shouldBe List(2)
    Rx.batch {
      b.stop()
      b := 2
    }
    o1.toList shouldBe List(2, 3, "done")
    c.get shouldBe 3

    val d  = Rx.variable(1)
    val o2 = record(Rx.computed(d)(identity))
    d.setException(IllegalStateException("x"))
    o2.toList shouldBe List(1, "failure:x")

    val e  = Rx.variable(1)
    val o3 = List.newBuilder[Int]
    val s  = Rx.computed(e)(identity).runContinuously(o3 += _)
    s.cancel
    e := 2
    o3.result() shouldBe List(1)
  }

  test("option variables are inputs") {
    val a   = Rx.optionVariable(Option(1))
    val out = record(Rx.computed(a)(_.getOrElse(0)))
    a := None
    out.toList shouldBe List(1, 0)
  }

  test("random graphs agree with naive recomputation") {
    for seed <- 0 until 100 do
      val rnd  = Random(seed)
      val vars = Vector.fill(4)(Rx.variable(rnd.nextInt(4)))
      // Each entry is the state and its naive recomputation
      val graph = (0 until 12).foldLeft(vars.map(v => (v: RxState[Int], () => v.get))) { (g, _) =>
        val (x, nx) = g(rnd.nextInt(g.size))
        val (y, ny) = g(rnd.nextInt(g.size))
        val m       = 2 + rnd.nextInt(4)
        g :+ (Rx.computed(x, y)((p, q) => (p * 3 + q) % m), () => (nx() * 3 + ny()) % m)
      }
      val outs = graph.map((s, _) => record(s))
      for _ <- 0 until 30 do
        val before = outs.map(_.size)
        val prev   = outs.map(_.last)
        Rx.batch {
          for _ <- 0 until 1 + rnd.nextInt(3) do
            vars(rnd.nextInt(vars.size)) := rnd.nextInt(4)
        }
        graph
          .zipWithIndex
          .foreach { case ((s, naive), i) =>
            val expected = naive()
            s.get shouldBe expected
            outs(i).last shouldBe expected
            val emitted =
              if prev(i) == expected then
                0
              else
                1
            outs(i).size - before(i) shouldBe emitted
          }
  }

end RxComputedTest
