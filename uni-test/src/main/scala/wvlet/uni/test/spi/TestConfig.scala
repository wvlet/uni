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
package wvlet.uni.test.spi

import wvlet.uni.log.Logger
import wvlet.uni.log.LogLevel
import wvlet.uni.test.compat
import wvlet.uni.test.fuzz.FuzzOptions

/**
  * Test configuration parsed from command-line arguments
  *
  * Supported arguments:
  *   - `-l debug` or `-l trace` : Set default log level
  *   - `-l:pattern=level` : Set log level for classes matching pattern (e.g.,
  *     `-l:wvlet.uni.*=debug`)
  *   - `<pattern>` : Run only tests whose name matches the pattern (see [[TestNamePattern]]). With
  *     several patterns, a test runs when it matches any of them
  *   - `-t:filter` : Run only top-level tests whose full name contains `filter`, where `*` stands
  *     for any text. Combines with patterns and tags by AND
  *   - `--tags <tag>` : Run only tests carrying `tag`; repeat to narrow further — each added tag is
  *     ANDed, like GitHub issue label filters, e.g. `--tags ui --tags slow` runs tests tagged both
  *     `ui` and `slow`
  *   - `--exclude-tags <tag>` : Skip tests carrying `tag` (exclude filter); repeatable
  *   - `--log-capture` / `--no-log-capture` : Write log messages of a suite into sbt's per-suite
  *     output, or keep them on the console. Defaults to on when the `CI` environment variable is
  *     set, since sbt may hold a suite's output until it ends and local runs should show logs live
  *   - `--fuzz-seconds <n>` / `--fuzz-iterations <n>` / `--fuzz-seed <n>` : Override the budget and
  *     the seed of fuzz targets (see [[wvlet.uni.test.fuzz.FuzzConfig]]). When an option repeats,
  *     the first value wins. A missing or bad value stops the run
  */
case class TestConfig(
    defaultLogLevel: Option[LogLevel] = None,
    logLevelPatterns: List[(String, LogLevel)] = Nil,
    testFilter: Option[String] = None,
    includeTags: Set[String] = Set.empty,
    excludeTags: Set[String] = Set.empty,
    logCapture: Option[Boolean] = None,
    namePatterns: List[String] = Nil,
    unknownOptions: List[String] = Nil,
    fuzz: FuzzOptions = FuzzOptions.empty,
    errors: List[String] = Nil
):
  /**
    * Whether a top-level test is selected by `-t:` and the name patterns
    */
  def includesName(name: String): Boolean =
    testFilter.forall(TestNamePattern.contains(_, name)) && includesNested(List(name))

  /**
    * Whether a test registered by a selected parent is selected. `-t:` and tags select top-level
    * tests only, so only the name patterns apply.
    */
  def includesNested(levels: List[String]): Boolean =
    namePatterns.isEmpty || namePatterns.exists(TestNamePattern.matches(_, levels))

  /**
    * A warning about the options that were not understood, if any
    */
  def warning: Option[String] =
    if unknownOptions.isEmpty then
      None
    else
      Some(
        s"[uni-test] Ignored unknown or incomplete test options: ${unknownOptions.mkString(", ")}"
      )

  /**
    * Whether log messages of a suite go to sbt's test loggers (see TestLogCapture)
    */
  def logCaptureEnabled: Boolean = logCapture.getOrElse(
    TestConfig.isCI(compat.env("CI").map("CI" -> _).toMap)
  )

  /**
    * Whether a test with the given tags should run under this config. A test runs when it carries
    * every `--tags` tag (AND — each added tag narrows the selection) and none of the
    * `--exclude-tags` tags. With no `--tags`, all tests are included. Exclusion wins over
    * inclusion.
    */
  def includesTags(tags: Set[String]): Boolean =
    includeTags.subsetOf(tags) && !tags.exists(excludeTags.contains)

end TestConfig

object TestConfig:

  /**
    * GitHub Actions, CircleCI, and most other CI services set `CI=true`
    */
  def isCI(env: Map[String, String]): Boolean = env
    .get("CI")
    .exists(v => v.nonEmpty && v != "false")

  /**
    * Parse command-line arguments into TestConfig
    */
  def parse(args: Array[String]): TestConfig =
    var config = TestConfig()
    var i      = 0

    while i < args.length do
      args(i) match
        case "-l" if i + 1 < args.length =>
          // -l debug or -l trace
          val levelStr = args(i + 1)
          LogLevel.unapply(levelStr) match
            case Some(level) =>
              config = config.copy(defaultLogLevel = Some(level))
            case None =>
              Console.err.println(s"Unknown log level: ${levelStr}")
          i += 2

        case s if s.startsWith("-l:") =>
          // -l:pattern=level format
          val spec = s.substring(3)
          spec.split("=", 2) match
            case Array(pattern, levelStr) =>
              LogLevel.unapply(levelStr) match
                case Some(level) =>
                  config = config.copy(logLevelPatterns =
                    (pattern, level) :: config.logLevelPatterns
                  )
                case None =>
                  Console.err.println(s"Unknown log level: ${levelStr}")
            case _ =>
              Console
                .err
                .println(s"Invalid log level pattern: ${s}. Expected format: -l:pattern=level")
          i += 1

        case "--tags" if i + 1 < args.length =>
          // --tags <tag> include filter; repeat to narrow by AND (e.g. --tags ui --tags slow).
          // If a union (OR) is ever needed, this is the natural place to also accept an expression
          // form (e.g. `--tags "ui|electron"`) without breaking the plain single-tag usage.
          val tag = args(i + 1).trim
          if tag.nonEmpty then
            config = config.copy(includeTags = config.includeTags + tag)
          i += 2

        case "--exclude-tags" if i + 1 < args.length =>
          // --exclude-tags <tag> exclude filter; repeatable
          val tag = args(i + 1).trim
          if tag.nonEmpty then
            config = config.copy(excludeTags = config.excludeTags + tag)
          i += 2

        case "--log-capture" =>
          config = config.copy(logCapture = Some(true))
          i += 1

        case "--no-log-capture" =>
          config = config.copy(logCapture = Some(false))
          i += 1

        case s @ ("--fuzz-seconds" | "--fuzz-iterations" | "--fuzz-seed") =>
          // A seed may be negative, so a dash alone doesn't mark the next option
          val value = args.lift(i + 1).map(_.trim).filterNot(_.matches("|-[^0-9].*"))
          value
            .toRight("missing value")
            .flatMap(FuzzOptions.set(FuzzOptions.empty, s.stripPrefix("--fuzz-"), _)) match
            case Right(option) =>
              // The first value wins, since sbt passes the arguments of testOnly before those that
              // the build adds with Tests.Argument
              config = config.copy(fuzz =
                FuzzOptions(
                  seconds = config.fuzz.seconds.orElse(option.seconds),
                  iterations = config.fuzz.iterations.orElse(option.iterations),
                  seed = config.fuzz.seed.orElse(option.seed)
                )
              )
            case Left(error) =>
              config = config.copy(errors = config.errors :+ s"${s}: ${error}")
          i += (
            if value.isDefined then
              2
            else
              1
          )

        case s if s.startsWith("-t:") =>
          // -t:testFilter for filtering tests by name
          config = config.copy(testFilter = Some(s.substring(3)))
          i += 1

        case s if s.startsWith("-") =>
          // Unknown option, or an option without its value. The next plain word may be its value
          // (e.g. `-u target/reports` meant for another framework), so it is not used as a pattern
          val hasValue = i + 1 < args.length && !args(i + 1).startsWith("-")
          val option   =
            if hasValue then
              s"${s} ${args(i + 1)}"
            else
              s
          config = config.copy(unknownOptions = config.unknownOptions :+ option)
          i += (
            if hasValue then
              2
            else
              1
          )

        case pattern =>
          if pattern.trim.nonEmpty then
            config = config.copy(namePatterns = config.namePatterns :+ pattern.trim)
          i += 1
    end while

    config

  end parse

  /**
    * Apply the test configuration (set log levels)
    */
  def apply(config: TestConfig): Unit =
    // Set default log level
    config
      .defaultLogLevel
      .foreach { level =>
        Logger.setDefaultLogLevel(level)
      }

    // Set pattern-based log levels
    config
      .logLevelPatterns
      .foreach { (pattern, level) =>
        Logger.setLogLevel(pattern, level)
      }

end TestConfig
