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
package wvlet.uni.test.fuzz

/**
  * Settings that override the ones in code for a single run, from the test options
  * `--fuzz-seconds`, `--fuzz-iterations`, and `--fuzz-seed`, or from the `UNI_FUZZ_*` environment
  * variables
  *
  * @param seconds
  *   time budget of each target; with it set, iterations no longer limit the run
  * @param iterations
  *   number of mutated inputs of each target
  * @param seed
  *   RNG seed
  */
final case class FuzzOptions(
    seconds: Option[Int] = None,
    iterations: Option[Int] = None,
    seed: Option[Long] = None
):
  /**
    * These options, with `other` for what they don't set. The budget is one setting, so a time
    * budget of `other` never cuts short the iterations asked for here.
    */
  def orElse(other: FuzzOptions): FuzzOptions =
    val budget =
      if seconds.isDefined || iterations.isDefined then
        this
      else
        other
    budget.copy(seed = seed.orElse(other.seed))

end FuzzOptions

object FuzzOptions:
  val empty: FuzzOptions = FuzzOptions()

  /**
    * Set the option `name` (`seconds`, `iterations`, or `seed`) of `options` to `value`, or return
    * what is wrong with the value
    */
  private[test] def set(
      options: FuzzOptions,
      name: String,
      value: String
  ): Either[String, FuzzOptions] =
    def budget: Either[String, Option[Int]] = value
      .toIntOption
      .filter(_ >= 0)
      .map(Some(_))
      .toRight(s"expected a whole number from 0 to ${Int.MaxValue}, but got '${value}'")
    name match
      case "seconds" =>
        budget.map(n => options.copy(seconds = n))
      case "iterations" =>
        budget.map(n => options.copy(iterations = n))
      case "seed" =>
        value
          .toLongOption
          .map(n => options.copy(seed = Some(n)))
          .toRight(s"expected a 64-bit integer, but got '${value}'")
      case _ =>
        Left("unknown fuzz option")

  /**
    * Read the `UNI_FUZZ_*` variables. Returns the options and a message for each value that can't
    * be used, which leaves its option unset. An empty value means that the variable is not set.
    */
  private[test] def fromEnv(env: String => Option[String]): (FuzzOptions, List[String]) =
    List(
      "seconds"    -> "UNI_FUZZ_SECONDS",
      "iterations" -> "UNI_FUZZ_ITERATIONS",
      "seed"       -> "UNI_FUZZ_SEED"
    ).foldLeft((empty, List.empty[String])) { case ((options, errors), (name, variable)) =>
      env(variable).map(_.trim).filter(_.nonEmpty).map(set(options, name, _)) match
        case Some(Right(updated)) =>
          (updated, errors)
        case Some(Left(error)) =>
          (options, errors :+ s"${variable}: ${error}")
        case None =>
          (options, errors)
    }

end FuzzOptions
