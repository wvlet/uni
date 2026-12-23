package wvlet.uni.rx

import wvlet.uni.test.UniTest

/**
  * Replays the cases generated from `spec/lean/UniSpec/RxPause.lean`: what a sink with limited room
  * receives from a `flatMap` each time its valve opens. The outer source and the nested streams are
  * each built from a list, an iterator, and a `concat` of single values.
  */
class RxPauseSpecTest extends UniTest:

  private type Source = Seq[Int] => Rx[Int]

  private val sources: Seq[(String, Source)] = Seq(
    "fromSeq"      -> (vs => Rx.fromSeq(vs)),
    "fromIterator" -> (vs => Rx.fromIterator(vs.iterator)),
    "concat"       -> (
      vs => vs.map(v => Rx.single(v)).foldRight(Rx.empty[Int]: Rx[Int])((v, rest) => v.concat(rest))
    )
  )

  private def parse(s: String): Seq[Int] =
    if s == "-" then
      Nil
    else
      s.split(" ").toSeq.map(_.toInt)

  private def upTo(x: Int): Seq[Int] = (1 to x).map(i => 10 * x + i)

  private def run(rx: Rx[Int], rooms: Seq[Int]): Seq[Seq[Int]] =
    val valve    = RxValve(null, body => body())
    var room     = rooms.head
    var received = Vector.empty[Int]
    if room == 0 then
      valve.close()
    RxRunner.runCancelable(rx, valve) { _ =>
      {
        case OnNext(v) =>
          received :+= v.asInstanceOf[Int]
          room -= 1
          if room == 0 then
            valve.close()
        case _ =>
      }
    }
    val first = received
    first +:
      rooms
        .tail
        .map { r =>
          received = Vector.empty
          room = r
          valve.open()
          valve.resume()
          received
        }

  for
    (outerName, outer)   <- sources
    (nestedName, nested) <- sources
  do
    test(s"flatMap of ${nestedName} over ${outerName}") {
      RxPauseSpecCases
        .cases
        .foreach { c =>
          val Array(xs, rooms, expected) = c.split(" \\| "): @unchecked
          val received = run(outer(parse(xs)).flatMap(x => nested(upTo(x))), parse(rooms))
          (c, received) shouldBe (c, expected.split(" / ").toSeq.map(parse))
        }
    }

end RxPauseSpecTest
