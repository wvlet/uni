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

import wvlet.uni.test.FuzzCheck
import wvlet.uni.test.TestSource
import wvlet.uni.test.check.Gen
import wvlet.uni.test.check.Shrink

/**
  * A fuzz target under construction: a name, settings, and how input bytes become an `A`. Chain
  * options and end with the code to fuzz:
  *
  * {{{
  *   fuzz("msgpack-unpack")
  *     .withSeedBytes(Array(0x93.toByte, 1, 2, 3))
  *     .withExpectedCases { case _: MessageException => } { bytes =>
  *       MessagePack.newUnpacker(bytes).unpackValue
  *     }
  * }}}
  *
  * Nothing runs until the code block is given, so a test that creates a target and never runs it
  * fails. Each option returns a new target, and all options mean what they mean in [[FuzzConfig]].
  */
sealed abstract class FuzzTarget[A, Self <: FuzzTarget[A, Self]] private[fuzz] (
    private[test] val marker: FuzzMarker,
    config: FuzzConfig
):
  protected def copyWith(config: FuzzConfig): Self

  protected def runWith(config: FuzzConfig, body: A => Any): Unit

  /** Run the target: replay the seeds and the corpus, then mutate them. */
  def apply(body: A => Any): Unit =
    marker.markRan()
    runWith(config.applyOverrides(marker.options(), FuzzCheck.env), body)

  private def update(f: FuzzConfig => FuzzConfig): Self = copyWith(f(config))

  def withIterations(n: Int): Self                    = update(_.withIterations(n))
  def withTimeBudgetMillis(millis: Long): Self        = update(_.withTimeBudgetMillis(millis))
  def noTimeBudget: Self                              = update(_.noTimeBudget)
  def withMaxLength(n: Int): Self                     = update(_.withMaxLength(n))
  def withSeed(s: Long): Self                         = update(_.withSeed(s))
  def noSeed: Self                                    = update(_.noSeed)
  def withSeeds(inputs: String*): Self                = update(_.withSeeds(inputs*))
  def withSeedBytes(inputs: Array[Byte]*): Self       = update(_.withSeedBytes(inputs*))
  def noSeeds: Self                                   = update(_.noSeeds)
  def withDictionary(tokens: String*): Self           = update(_.withDictionary(tokens*))
  def withDictionaryBytes(tokens: Array[Byte]*): Self = update(_.withDictionaryBytes(tokens*))
  def noDictionary: Self                              = update(_.noDictionary)
  def withCorpusDir(dir: String): Self                = update(_.withCorpusDir(dir))
  def noCorpusDir: Self                               = update(_.noCorpusDir)
  def withCrashDir(dir: String): Self                 = update(_.withCrashDir(dir))
  def withEnvOverrides: Self                          = update(_.withEnvOverrides)

  /**
    * Ignore the `--fuzz-*` test options and the `UNI_FUZZ_*` environment variables, for tests that
    * depend on an exact budget or seed
    */
  def noEnvOverrides: Self                        = update(_.noEnvOverrides)
  def withMaxReduceSteps(n: Int): Self            = update(_.withMaxReduceSteps(n))
  def withGenSize(n: Int): Self                   = update(_.withGenSize(n))
  def withSlowInputMillis(millis: Long): Self     = update(_.withSlowInputMillis(millis))
  def noSlowInputMillis: Self                     = update(_.noSlowInputMillis)
  def withFeatureGuidance: Self                   = update(_.withFeatureGuidance)
  def noFeatureGuidance: Self                     = update(_.noFeatureGuidance)
  def withExpected(p: Throwable => Boolean): Self = update(_.withExpected(p))

  /**
    * Accept exceptions matched by `pf` as rejections of invalid input, in addition to those already
    * accepted.
    */
  def withExpectedCases(pf: PartialFunction[Throwable, Any]): Self = update(_.withExpectedCases(pf))

end FuzzTarget

/** A fuzz target that reads bytes or text. */
final class Fuzz[A] private[test] (
    marker: FuzzMarker,
    config: FuzzConfig,
    decode: Array[Byte] => A,
    text: Boolean
) extends FuzzTarget[A, Fuzz[A]](marker, config):
  override protected def copyWith(config: FuzzConfig): Fuzz[A] = Fuzz(marker, config, decode, text)

  override protected def runWith(config: FuzzConfig, body: A => Any): Unit = FuzzCheck.run(
    marker.target,
    config,
    bytes => Some(decode(bytes)),
    body,
    marker.source,
    text = text
  )

/** A fuzz target over the values of a generator. */
final class FuzzGen[A] private[test] (
    marker: FuzzMarker,
    config: FuzzConfig,
    gen: Gen[A],
    shrink: Shrink[A]
) extends FuzzTarget[A, FuzzGen[A]](marker, config):
  override protected def copyWith(config: FuzzConfig): FuzzGen[A] = FuzzGen(
    marker,
    config,
    gen,
    shrink
  )

  /** Shrink the reduced value of a failure further, such as with `Shrink.tree`. */
  def withShrink(shrink: Shrink[A]): FuzzGen[A] = FuzzGen(marker, config, gen, shrink)

  /** Report the reduced value as is. This is the default. */
  def noShrink: FuzzGen[A] = withShrink(Shrink.none[A])

  override protected def runWith(config: FuzzConfig, body: A => Any): Unit = FuzzCheck.run(
    marker.target,
    config,
    bytes => FuzzCheck.generate(gen, bytes, config.genSize),
    body,
    marker.source,
    bytes => FuzzCheck.generate(gen, bytes, config.genSize).map(FuzzCheck.show),
    shrink = Some(shrink)
  )

/**
  * Shared by every copy of a target, to tell whether any of them has run
  *
  * @param options
  *   reads the suite's test options when the target runs, since a suite that creates a target in
  *   its constructor receives them later
  */
private[test] final class FuzzMarker(
    val target: String,
    val source: TestSource,
    val options: () => FuzzOptions
):
  @volatile
  private var _ran = false

  def markRan(): Unit = _ran = true
  def hasRun: Boolean = _ran
