---
description: "Run UniTest from sbt: select suites, names, and tags, set log levels, read the test output, and capture logs in CI."
---

# Running Tests

## sbt commands

Start with the [sbt Cheat Sheet](./#sbt-cheat-sheet) for the commands you need most.

### Selecting tests

```bash
sbt "testOnly *MyTest"                  # one suite
sbt "my-project/testOnly *MyTest"       # one suite of a module
sbt "testOnly com.example.*"            # a package
sbt "testOnly * -- encode"              # top-level tests whose name contains "encode"
sbt "testOnly * -- enc*ID"              # * stands for any text
sbt "testOnly * -- encode decode"       # tests matching either pattern
sbt 'testOnly * -- "encode an ID"'      # a name with spaces
sbt "testOnly * -- outer/inner"         # nested tests
sbt "testOnly * -- */inner"             # nested tests of any parent
sbt "testOnly * -- --tags integration"  # by tag
sbt "testOnly * -- --exclude-tags slow"
```

A pattern matches anywhere in a test name and is case-sensitive. Quote a pattern that
contains spaces.

To select nested tests, join the names with `/`. Spaces around it are optional. The
bodies of the enclosing tests run too, because they define the nested tests. A pattern
without `/` selects top-level tests and runs all tests inside them.

When you combine a pattern, `-t:`, and tags, a test must match all of them. `-t:` and tags
look at top-level tests only. Suites without a match print `No tests found`. For tags, see
[Organizing Tests](./organizing#selecting-tests-by-tag).

UniTest prints a warning for options it does not know. To pass options to another test
framework in the same build, scope them with `Tests.Argument(framework, ...)`.

::: warning Use testOnly with options on sbt 2
On sbt 2, `test` skips suites that passed before and have not changed, even when you
pass it a different name pattern. `testOnly` always runs what it selects. Skipped property
and fuzz tests try no new inputs. Use `testFull` or `testOnly` to run them again.
:::

### Log levels

Every `UniTest` can log with `debug(...)`, `info(...)`, and the other log methods.
Messages below `info` are hidden by default:

```bash
sbt "testOnly *MyTest -- -l debug"                # everything at debug or above
sbt "testOnly *MyTest -- -l trace"
sbt "testOnly *MyTest -- -l:com.example.*=debug"  # only one package
```

### Combining options

```bash
sbt "testOnly *MyTest -- encode -l debug"
sbt "testOnly * -- --tags slow -l:com.example.*=trace"
```

### Options

| Option (after `--`) | Meaning |
|:--------------------|:--------|
| `<pattern>` | Run tests whose name matches the pattern, where `*` stands for any text. Repeat to add more tests |
| `-t:<text>` | Run top-level tests whose name contains the text, where `*` stands for any text |
| `-l <level>` | Default log level: `error`, `warn`, `info`, `debug`, `trace`, `off`, or `all` |
| `-l:<pattern>=<level>` | Log level of the classes that match a pattern. Repeatable |
| `--tags <tag>` | Run tests that have the tag. Repeat to require all of them |
| `--exclude-tags <tag>` | Leave out tests that have the tag. Repeatable |
| `--log-capture`, `--no-log-capture` | Write logs into sbt's output of each suite, or not (see [Test Output](#test-output)) |
| `--fuzz-seconds <n>` | Run each fuzz target for `n` seconds, in this run only (see [Longer runs and replays](./fuzzing#longer-runs-and-replays)) |
| `--fuzz-iterations <n>` | Mutate `n` inputs per fuzz target |
| `--fuzz-seed <n>` | Start fuzz targets from this seed, to replay a failure |

::: tip Scala.js tests in a real browser
To run Scala.js tests of DOM, web, and Electron code in a headless browser, see the
[sbt-uni-playwright Plugin](/build/sbt-uni-playwright).
:::

## Test output

UniTest marks each result with a status symbol:

| Symbol | Status | Description |
|--------|--------|-------------|
| `+` | Success | Test passed |
| `-` | Failure | Assertion failed |
| `-` | Ignored | Test was ignored. The line says `ignored - <reason>` |
| `x` | Error | Unexpected exception |
| `~` | Skipped | Test was skipped |
| `?` | Pending | Test not implemented |
| `!` | Cancelled | Setup failed |

A suite that skips or cancels itself in its constructor or `beforeAll` is not counted as failed.

When the `CI` environment variable is set, UniTest writes the logs of a suite into sbt's output for that suite, on the JVM and Scala.js. Each log then appears above the result of the test that wrote it. Local runs write logs straight to the console, where they show up live. On the JVM, logs from threads other than the suite's, such as a server's worker pool, always go to the console. In a browser, UniTest sees `CI` when the tests run with [sbt-uni-playwright](/build/sbt-uni-playwright). To override the default, pass a test argument:

```scala sbt
Test / testOptions += Tests.Argument("--log-capture")    // or "--no-log-capture"
```
