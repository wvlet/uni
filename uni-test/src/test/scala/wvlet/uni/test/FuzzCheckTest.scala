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
package wvlet.uni.test

import java.nio.charset.StandardCharsets
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Random
import wvlet.uni.io.FileSystem
import wvlet.uni.io.IOPath
import wvlet.uni.rx.Rx
import wvlet.uni.test.check.Gen
import wvlet.uni.test.fuzz.ByteMutator
import wvlet.uni.test.fuzz.Fuzz
import wvlet.uni.test.fuzz.FuzzConfig
import wvlet.uni.test.fuzz.FuzzOptions
import wvlet.uni.test.fuzz.Reduce

class FuzzCheckTest extends UniTest:
  private given ExecutionContext = wvlet.uni.test.compat.executionContext

  override protected def fuzzConfig =
    super.fuzzConfig.withSeed(42L).withCrashDir("target/fuzz-test").noEnvOverrides

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  test("replays every seed before mutating") {
    val seen = ArrayBuffer.empty[String]
    fuzz("replay")
      .withIterations(0)
      .withSeeds("a", "bc") { bytes =>
        seen += String(bytes, StandardCharsets.UTF_8)
      }
    seen.toSeq shouldBe Seq("a", "bc")
  }

  test("runs the configured number of mutated inputs") {
    var count = 0
    fuzz("count")
      .withIterations(200)
      .withSeeds("seed") { _ =>
        count += 1
      }
    count shouldBe 201
  }

  test("accepts expected exceptions as rejections") {
    fuzz("expected")
      .withIterations(300)
      .withSeeds("{}")
      .withExpectedCases { case _: IllegalArgumentException =>
      } { bytes =>
        if bytes.length != 2 then
          throw IllegalArgumentException("bad length")
      }
  }

  test("finds a planted bug and reduces the input") {
    val ex = intercept[AssertionFailure] {
      fuzz("planted")
        .withIterations(5000)
        .withSeeds("hello world") { bytes =>
          if bytes.contains(0xff.toByte) then
            throw IllegalStateException("found 0xff")
        }
    }
    val msg = ex.getMessage
    msg shouldContain "Fuzz target planted failed"
    msg shouldContain "IllegalStateException"
    msg shouldContain "input (1 bytes"
    msg shouldContain ": ff"
    // The hint names the inputs to run, since a long run finds failures past the default budget
    val hint =
      "-- --fuzz-seed 42 --fuzz-iterations ([0-9]+), or UNI_FUZZ_SEED=42 UNI_FUZZ_ITERATIONS=([0-9]+)"
        .r
        .findFirstMatchIn(msg)
    hint.isDefined shouldBe true
    val iterations = hint.get.group(1).toInt
    hint.get.group(2).toInt shouldBe iterations

    def replay(n: Int): Unit =
      fuzz("planted")
        .withIterations(n)
        .withSeeds("hello world") { bytes =>
          if bytes.contains(0xff.toByte) then
            throw IllegalStateException("found 0xff")
        }
    intercept[AssertionFailure](replay(iterations))
    replay(iterations - 1)
  }

  test("reports an assertion failure in the body") {
    val ex = intercept[AssertionFailure] {
      fuzz("assertion")
        .withIterations(0)
        .withSeeds("x") { bytes =>
          bytes.length shouldBe 2
        }
    }
    ex.getMessage shouldContain "Fuzz target assertion failed on input 1"
    ex.getMessage shouldContain "seed=42 (replay with -- --fuzz-seed 42, or UNI_FUZZ_SEED=42)"
  }

  test("saves the failing input under the crash directory") {
    if FileSystem.isBrowser then
      skip("no file system in browsers")
    val ex = intercept[AssertionFailure] {
      fuzz("saved")
        .withIterations(0)
        .withSeeds("boom") { _ =>
          throw IllegalStateException("boom")
        }
    }
    // Every input fails with the same exception, so the reducer drops all bytes.
    val file =
      IOPath.parse("target/fuzz-test/saved") / s"crash-${FuzzCheck.hash(Array.emptyByteArray)}"
    ex.getMessage shouldContain s"saved to ${file.path}"
    FileSystem.exists(file) shouldBe true
    FileSystem.readString(IOPath.parse(s"${file.path}.report")) shouldContain "crash_id: "
  }

  test("replays files in the corpus directory") {
    if FileSystem.isBrowser then
      skip("no file system in browsers")
    val dir = IOPath.parse("target/fuzz-test-corpus/files")
    FileSystem.createDirectoryIfNotExists(dir)
    FileSystem.writeBytes(dir / "case-1", utf8("from-file"))
    val seen = ArrayBuffer.empty[String]
    fuzz("files")
      .withIterations(0)
      .withCorpusDir("target/fuzz-test-corpus") { bytes =>
        seen += String(bytes, StandardCharsets.UTF_8)
      }
    seen.toSeq shouldBe Seq("from-file")
  }

  test("fuzzString decodes inputs as UTF-8") {
    val seen = ArrayBuffer.empty[String]
    fuzzString("string")
      .withIterations(0)
      .withSeeds("こんにちは") { s =>
        seen += s
      }
    seen.toSeq shouldBe Seq("こんにちは")
  }

  test("read environment variables on every platform") {
    FuzzCheck.env("PATH").exists(_.nonEmpty) shouldBe true
    FuzzCheck.env("UNI_FUZZ_NO_SUCH_VARIABLE") shouldBe None
  }

  private val noEnv: String => Option[String] = _ => None

  test("environment variables override the budget and seed") {
    val env = Map("UNI_FUZZ_ITERATIONS" -> "7", "UNI_FUZZ_SEED" -> "9")
    val c   = FuzzConfig().withTimeBudgetMillis(1).applyOverrides(FuzzOptions.empty, env.get)
    c.iterations shouldBe 7
    c.timeBudgetMillis shouldBe None
    c.seed shouldBe Some(9L)
    val timed = FuzzConfig().applyOverrides(FuzzOptions.empty, Map("UNI_FUZZ_SECONDS" -> "3").get)
    timed.timeBudgetMillis shouldBe Some(3000L)
    timed.iterations shouldBe Int.MaxValue
  }

  test("test options override the budget and seed in code") {
    val code = FuzzConfig().withSeed(1).withIterations(5).withTimeBudgetMillis(1)
    code.applyOverrides(FuzzOptions.empty, noEnv) shouldBe code

    val seed = code.applyOverrides(FuzzOptions(seed = Some(9)), noEnv)
    seed shouldBe code.withSeed(9)

    val iterations = code.applyOverrides(FuzzOptions(iterations = Some(7)), noEnv)
    iterations shouldBe code.withIterations(7).noTimeBudget

    // The largest value must not overflow the milliseconds
    val timed = code.applyOverrides(
      FuzzOptions(seconds = Some(Int.MaxValue), iterations = Some(7)),
      noEnv
    )
    timed shouldBe code.withIterations(Int.MaxValue).withTimeBudgetMillis(2147483647000L)
  }

  test("test options come before environment variables") {
    val env =
      Map("UNI_FUZZ_SECONDS" -> "3", "UNI_FUZZ_ITERATIONS" -> "7", "UNI_FUZZ_SEED" -> "9").get
    def run(options: FuzzOptions): FuzzConfig = FuzzConfig().applyOverrides(options, env)

    val seconds = run(FuzzOptions(seconds = Some(5)))
    seconds.timeBudgetMillis shouldBe Some(5000L)
    seconds.seed shouldBe Some(9L)

    // UNI_FUZZ_SECONDS doesn't cut the requested iterations short
    val iterations = run(FuzzOptions(iterations = Some(100)))
    iterations.iterations shouldBe 100
    iterations.timeBudgetMillis shouldBe None

    val seed = run(FuzzOptions(seed = Some(1)))
    seed.seed shouldBe Some(1L)
    seed.timeBudgetMillis shouldBe Some(3000L)
  }

  test("noEnvOverrides ignores test options and environment variables") {
    val exact = FuzzConfig().withIterations(5).withSeed(1).noEnvOverrides
    exact.applyOverrides(
      FuzzOptions(Some(1), Some(2), Some(3)),
      Map("UNI_FUZZ_SECONDS" -> "3", "UNI_FUZZ_SEED" -> "9").get
    ) shouldBe exact
  }

  test("bad environment variables are reported and leave the setting alone") {
    val (options, errors) = FuzzOptions.fromEnv(
      Map("UNI_FUZZ_SECONDS" -> "5m", "UNI_FUZZ_ITERATIONS" -> "-1", "UNI_FUZZ_SEED" -> " 9 ").get
    )
    options shouldBe FuzzOptions(seed = Some(9))
    errors.size shouldBe 2
    errors(0) shouldContain "UNI_FUZZ_SECONDS"
    errors(0) shouldContain "'5m'"
    errors(1) shouldContain "UNI_FUZZ_ITERATIONS"
    // CI passes an empty seed for a fresh one
    FuzzOptions.fromEnv(Map("UNI_FUZZ_SEED" -> "").get) shouldBe (FuzzOptions.empty, Nil)
  }

  test("mutations are deterministic for a seed and respect maxLength") {
    def run(seed: Long): Seq[Seq[Byte]] =
      val rng = Random(seed)
      (0 until 500).map { _ =>
        ByteMutator
          .mutate(utf8("SELECT 1"), utf8("FROM t"), IndexedSeq(utf8("WHERE")), rng, 16)
          .toSeq
      }
    val a = run(1L)
    a shouldBe run(1L)
    a.forall(_.length <= 16) shouldBe true
    (a.distinct.size > 100) shouldBe true
  }

  test("ddmin keeps only the elements the failure needs") {
    val input = (0 until 100).toIndexedSeq
    Reduce.ddmin[Int](input, c => c.contains(3) && c.contains(71), 10000) shouldBe IndexedSeq(3, 71)
  }

  test("ddmin returns an empty input when it still fails") {
    Reduce.ddmin[Int](IndexedSeq(1, 2, 3), _ => true, 100) shouldBe IndexedSeq.empty
  }

  test("Reduce.bytes zeroes bytes that do not matter") {
    val reduced = Reduce.bytes(utf8("abXcd"), b => b.length >= 2 && b(1) == 'X'.toByte, 10000)
    reduced.toSeq shouldBe Seq[Byte](0, 'X'.toByte)
  }

  test("fuzzGen finds a failing value and reports it") {
    val ex = intercept[AssertionFailure] {
      fuzzGen("gen-sum", Gen.listOf(Gen.chooseNum(0, 1000))).withIterations(5000) { xs =>
        if xs.sum > 1500 then
          throw IllegalStateException("sum too large")
      }
    }
    ex.getMessage shouldContain "Fuzz target gen-sum failed"
    ex.getMessage shouldContain "value: List("
    ex.getMessage shouldContain "IllegalStateException"
    // Without a shrink, the report shows only the value the bytes decode to
    ex.getMessage shouldNotContain "shrunk value"
  }

  test("Reduce.tokens keeps whole tokens") {
    val reduced = Reduce.tokens(
      utf8("select a, b from t where x = 1/0"),
      c => String(c, StandardCharsets.UTF_8).contains("1/0"),
      10000
    )
    String(reduced, StandardCharsets.UTF_8) shouldBe "1/0"
  }

  test("Reduce.text reduces a long query to the failing token") {
    val query = (1 to 50).map(i => s"select c${i}, sum(v) from t${i} group by c${i}\n").mkString
    val input = utf8(query.replace("sum(v) from t37", "sum(boom) from t37"))
    // A parser-like target: it fails on `boom` only when the text still tokenizes cleanly
    var calls   = 0
    val reduced = Reduce.text(
      input,
      { c =>
        calls += 1
        val s = String(c, StandardCharsets.UTF_8)
        s.split("[^A-Za-z0-9_]+").contains("boom")
      },
      10000
    )
    String(reduced, StandardCharsets.UTF_8) shouldBe "boom"
    (calls <= 10000) shouldBe true
  }

  test("Reduce.text keeps bytes that are not valid UTF-8") {
    val input   = Array[Byte]('a', ' ', 0xff.toByte, 0xfe.toByte, ' ', 'b')
    val reduced = Reduce.text(input, c => c.contains(0xff.toByte), 1000)
    reduced.toSeq shouldBe Seq(0xff.toByte)
  }

  test("Reduce.text stays within the step budget") {
    var calls = 0
    Reduce.text(
      utf8("a b c d e f g h i j k l m n o p"),
      { c =>
        calls += 1
        c.length > 3
      },
      7
    )
    (calls <= 7) shouldBe true
  }

  test("fuzzString reduces by tokens and keeps the text readable") {
    val ex = intercept[AssertionFailure] {
      fuzzString("text-reduce")
        .withIterations(0)
        .withSeeds("select error from t") { s =>
          if s.split("[^A-Za-z]+").contains("error") then
            throw IllegalStateException("found error")
        }
    }
    ex.getMessage shouldContain "as text: \"error\""
  }

  test("fuzzGen explores values without seeds") {
    val seen = scala.collection.mutable.Set.empty[Int]
    fuzzGen("gen-explore", Gen.chooseNum(0, 1000000)).withIterations(500) { x =>
      seen += x
    }
    (seen.size > 100) shouldBe true
  }

  test("fuzzGen skips inputs the generator cannot decode") {
    var count = 0
    fuzzGen("gen-filter", Gen.chooseNum(0, 10).filter(_ > 100)).withIterations(5) { _ =>
      count += 1
    }
    count shouldBe 0
  }

  test("generators read 0 once the bytes run out") {
    val gen = Gen.listOf(Gen.chooseNum(0, 1000))
    FuzzCheck.generate(gen, Array.emptyByteArray, 32) shouldBe Some(List.empty)
    FuzzCheck.generate(Gen.chooseNum(5, 10), Array.emptyByteArray, 32) shouldBe Some(5)
    val bytes = Array.tabulate[Byte](64)(i => (i * 37).toByte)
    FuzzCheck.generate(gen, bytes, 32) shouldBe FuzzCheck.generate(gen, bytes, 32)
  }

  test("fails on an input that is slow twice in a row") {
    val ex = intercept[AssertionFailure] {
      fuzz("slow")
        .withIterations(0)
        .withSeeds("slow!")
        .withSlowInputMillis(5) { bytes =>
          if bytes.length >= 4 then
            val start = System.nanoTime()
            while System.nanoTime() - start < 15000000L do
              (
            )
        }
    }
    ex.getMessage shouldContain "SlowInput"
    ex.getMessage shouldContain "input (4 bytes, reduced from 5)"
  }

  // A target that fails only on inputs starting with "FUZZ"
  private def magic(reportFeatures: Boolean)(bytes: Array[Byte]): Unit =
    val n = bytes.iterator.zip("FUZZ".iterator).takeWhile((b, c) => b == c.toByte).size
    if reportFeatures && n > 0 then
      fuzzFeature(s"prefix-${n}")
    if n == 4 then
      throw IllegalStateException("found FUZZ")

  test("fuzzFeature guides the search toward deeper states") {
    def target(name: String) = fuzz(name).withSeed(3L).withIterations(50000).withSeeds("abcd")
    val ex                   = intercept[AssertionFailure] {
      target("guided")(magic(reportFeatures = true))
    }
    ex.getMessage shouldContain "found FUZZ"
    ex.getMessage shouldContain "explored: "
    // Without features, the same budget does not find it
    target("unguided").noFeatureGuidance(magic(reportFeatures = true))
  }

  test("rejection messages guide the search without fuzzFeature calls") {
    val target = fuzz("rejections")
      .withSeed(3L)
      .withIterations(50000)
      .withSeeds("abcd")
      .withExpectedCases { case _: IllegalArgumentException =>
      }
    val ex = intercept[AssertionFailure] {
      // A parser of the keyword CAFE whose error names the next expected letter
      target { bytes =>
        val n = bytes.iterator.zip("CAFE".iterator).takeWhile((b, c) => b == c.toByte).size
        if n == 4 then
          throw IllegalStateException("found CAFE")
        else
          throw IllegalArgumentException(s"expected ${"CAFE".charAt(n)}")
      }
    }
    ex.getMessage shouldContain "found CAFE"
  }

  test("fuzzFeature outside a fuzz target does nothing") {
    fuzzFeature("ignored")
  }

  test("options start from the suite's fuzzConfig") {
    val ex = intercept[AssertionFailure] {
      fuzz("suite-config")
        .withIterations(0)
        .withSeeds("x") { _ =>
          throw IllegalStateException("x")
        }
    }
    ex.getMessage shouldContain "seed=42"
    // The path in the message uses the platform's separator
    val dir = IOPath.parse("target/fuzz-test/suite-config")
    ex.getMessage shouldContain s"saved to ${dir.path}"
  }

  test("options return a new target and leave the original unchanged") {
    def replayed(target: Fuzz[String]): Seq[String] =
      val seen = ArrayBuffer.empty[String]
      target(seen += _)
      seen.toSeq
    val one = fuzzString("immutable").withIterations(0).withSeeds("a")
    val two = one.withSeeds("b")
    replayed(one) shouldBe Seq("a")
    replayed(two) shouldBe Seq("a", "b")
  }

  private def execute(body: => Any): Future[TestResult] = executeTest(
    TestDef("fuzz-target", () => body)
  )

  private def shouldReportUnrun(result: Future[TestResult]): Future[Any] = result.map {
    case TestResult.Failure(_, msg, _) =>
      msg shouldContain "Fuzz target forgotten never ran"
    case other =>
      fail(s"Expected a failure, but got ${other}")
  }

  test("a target without a code block fails the test") {
    shouldReportUnrun(execute(fuzz("forgotten").withSeeds("x")))
  }

  test("a target without a code block fails the test before its last statement") {
    shouldReportUnrun(
      execute {
        fuzzGen("forgotten", Gen.alphaStr).withIterations(1)
        fuzz("ran").withIterations(0) { _ =>
        }
      }
    )
  }

  test("a target without a code block fails a test that returns a Future") {
    shouldReportUnrun(
      execute {
        fuzz("forgotten")
        Future.successful(1)
      }
    )
  }

  test("an Rx that ends in a target without a code block fails the test") {
    shouldReportUnrun(execute(Rx.single(1).map(_ => fuzz("forgotten").withSeeds("x"))))
  }

  test("a Future that ends in a target without a code block fails the test") {
    shouldReportUnrun(execute(Future(fuzz("forgotten").withSeeds("x"))))
  }

  test("a target that runs after its Future completes passes") {
    execute {
      val target = fuzz("later").withIterations(0)
      Future(target(_ => ()))
    }.map(_ shouldBe TestResult.Success("fuzz-target"))
  }

  test("skipping takes precedence over a target without a code block") {
    execute {
      fuzz("forgotten")
      skip("not here")
    }.map {
      _ shouldMatch { case _: TestResult.Skipped =>
      }
    }
  }

end FuzzCheckTest
