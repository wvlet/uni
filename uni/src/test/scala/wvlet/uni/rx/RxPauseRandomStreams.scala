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

import scala.util.Random

/**
  * Random streams of synchronous sources, with the values that each one emits. Every source is read
  * to its end before the next value of an outer one, so nothing replaces a running nested stream.
  */
private[rx] object RxPauseRandomStreams:
  case class Stream(name: String, rx: () => Rx[Int], values: Seq[Int])

  private class Failed(val value: Int) extends Exception("expected")

  def stream(random: Random, depth: Int): Stream =
    if depth == 0 then
      source(random)
    else
      val in = stream(random, depth - 1)
      random.nextInt(7) match
        case 0 =>
          val other = stream(random, depth - 1)
          Stream(
            s"(${in.name} ++ ${other.name})",
            () => in.rx().concat(other.rx()),
            in.values ++ other.values
          )
        case 1 =>
          val other = stream(random, depth - 1)
          Stream(
            s"(${in.name} merge ${other.name})",
            () => in.rx().merge(other.rx()),
            in.values ++ other.values
          )
        case 2 | 3 =>
          val nested = nestedStreams(random, depth)
          Stream(
            s"${in.name}.flatMap(${nested.map(_.name).mkString(" | ")})",
            () => in.rx().flatMap(x => pick(nested, x).rx()),
            in.values.flatMap(x => pick(nested, x).values)
          )
        case 4 | 5 =>
          val nested      = nestedStreams(random, depth)
          val parallelism = 1 + random.nextInt(2)
          Stream(
            s"${in.name}.parFlatMap(${parallelism})(${nested.map(_.name).mkString(" | ")})",
            () => in.rx().parFlatMap(parallelism)(x => pick(nested, x).rx()),
            in.values.flatMap(x => pick(nested, x).values)
          )
        case _ =>
          val nested = nestedStreams(random, depth)
          Stream(
            s"${in.name}.recoverWith(${nested.map(_.name).mkString(" | ")})",
            () =>
              in.rx()
                .map(x =>
                  if x % 2 == 0 then
                    throw Failed(x)
                  else
                    x
                )
                .recoverWith { case e: Failed =>
                  pick(nested, e.value).rx()
                },
            in.values
              .flatMap(x =>
                if x % 2 == 0 then
                  pick(nested, x).values
                else
                  Seq(x)
              )
          )
      end match

  end stream

  private def nestedStreams(random: Random, depth: Int): Seq[Stream] =
    Seq.fill(2)(stream(random, random.nextInt(depth)))

  private def pick(streams: Seq[Stream], x: Int): Stream = streams((x & 0x7fffffff) % streams.size)

  private def source(random: Random): Stream =
    val values = Seq.fill(random.nextInt(4))(random.nextInt(1000))
    random.nextInt(4) match
      case 0 =>
        Stream(
          s"iterator${values.mkString("(", ",", ")")}",
          () => Rx.fromIterator(values.iterator),
          values
        )
      case 1 =>
        val v = random.nextInt(1000)
        Stream(s"single(${v})", () => Rx.single(v), Seq(v))
      case 2 =>
        Stream(
          s"queue${values.mkString("(", ",", ")")}",
          () =>
            val q = Rx.queue[Int]()
            values.foreach(q.put)
            q.stop()
            q
          ,
          values
        )
      case _ =>
        Stream(s"list${values.mkString("(", ",", ")")}", () => Rx.fromSeq(values), values)

end RxPauseRandomStreams
