# Configure a fuzz run with test options

## Goals

- `testOnly *FuzzTest -- --fuzz-seconds 300` changes the fuzz budget of that run only, also from an sbt shell that is already open.
- A mistyped value stops the run instead of being ignored.

## Background

- A fuzz target takes its settings from code (`fuzzConfig`, `withIterations`), and `UNI_FUZZ_SECONDS`, `UNI_FUZZ_ITERATIONS`, and `UNI_FUZZ_SEED` override them. An open sbt shell can't change its environment, and a bad value is dropped silently.
- The fuzz workflows of uni and Wvlet use the variables, and set `UNI_FUZZ_SEED` to an empty string for a fresh seed. An empty value must keep meaning "not set".
- Every platform creates a runner from the full argument list where the suites run: in sbt or in the forked JVM, and in the Node.js, browser, or native process through `slaveRunner`. `UniTestTask` holds the parsed `TestConfig`, but the suite instance never sees it.
- sbt runs suites of several projects in one JVM, so a process-wide setting would leak between runs.
- The JUnit engine takes no test options.

## Design

Lane: Express — the user approved the design and the pull request in the launch prompt. Merge is not authorized.

- User flow: a developer types `testOnly *JSONFuzzTest -- --fuzz-seconds 300`. A failure prints the options that replay it, and the developer pastes them after `testOnly *JSONFuzzTest`. Without the options, the next run is back to the settings in code.
- **Options.** `--fuzz-seconds <n>`, `--fuzz-iterations <n>`, and `--fuzz-seed <n>`, also from a build with `Tests.Argument`.
- **Order.** Test options, then environment variables, then code. The budget counts as one setting: with `--fuzz-iterations`, an exported `UNI_FUZZ_SECONDS` no longer applies, since it would cut the run short, and neither does a time budget set in code. When one source sets both, seconds win, as with the variables today.
- **Per suite instance.** The task gives the options to the suite instance it created, and a target reads them when it runs. Nothing is global.
- **`noEnvOverrides`** ignores the options too and keeps its name, since renaming would break its users for little gain.
- **Bad values.** A missing, non-numeric, or negative budget value of an option stops the run before any suite starts. A bad value of a variable prints one warning per run and is ignored as before, since the environment may be set for other builds. A negative budget variable, which ran no mutated input until now, is such a bad value.
- **Replay.** The `seed=` line of the report, which the nightly summary keeps, prints `-- --fuzz-seed 42` and, when a mutated input failed, the `--fuzz-iterations` that reaches it: a failure found after minutes is not reached within the default 1,000 inputs. It also prints the variables.
- Tests cover parsing, the order, `noEnvOverrides`, bad values, and a real suite run through the runner on every platform. `testOnly` runs of a real suite with the options, on the JVM (also forked), Node.js, a browser, and Native, are checked by hand.
- The docs and the `uni` skill tell users to set fuzz settings in test code, and present the options only for a one-off long run and for replaying a failure (the user's decision, 2026-12-27).

## Alternatives and Why Not?

- **A global or a thread-local set by the runner.** A global leaks between parallel suites, and a thread-local misses targets that run in a Future or Rx callback.
- **Copy the options into environment-like system properties.** Global as well, and they don't reach Node.js, browsers, or native processes.
- **Fail on a bad environment variable.** Would break runs that pass today, and the options now cover the strict case.
