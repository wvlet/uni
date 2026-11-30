# Select UniTest tests by name pattern

## Goals

- `testOnly *CodeTest -- enc*ID` runs the matching tests.
- An option UniTest does not know prints a warning, so a typo no longer runs a different set of tests unnoticed.

## Background

- `TestConfig.parse` drops every argument it does not know, so `-- encode` runs all tests. `-t:` is a literal substring match.
- Nested tests are registered only when their parent runs, and are named `outer / inner`. A nested test cannot be found without running its parent.
- After a container runs, the sbt runner queues every registered test that has not run, not only its children. Found while reading: `-t:outer` therefore also runs the unselected top-level tests. The same applies to tag filters.
- `Tests.Argument` without a framework goes to all frameworks in a build, so UniTest can receive options meant for another one (`-oDF`, `-u target/reports`).
- The JUnit engine selects by unique ID and does not use `TestConfig`. Scala.js and Scala Native create extra runners through `slaveRunner`.

## Design

Lane: Standard — new command-line behavior. The user approved the feature in the launch prompt, so no direction card. Merge is not authorized.

- User flow: a developer types `testOnly *CodeTest -- enc*ID`. Only matching tests run; a suite without a match prints `No tests found`, also when only containers ran. A name with spaces is quoted, as with `-t:`. Removing the pattern runs everything again.
- **One matching rule.** A pattern matches anywhere in the name, case-sensitively; `*` stands for any text. `encode` and `enc*ID` both match `encode an ID`. `-t:` follows the same rule, so it keeps its substring meaning and gains `*`. It is not split into levels.
- **Nested tests.** ` / ` in a pattern separates levels: `outer / inner` runs `outer`'s body, then only the children matching `inner`. A pattern without ` / ` selects top-level tests, and their children run with them, as today.
  - A selected top-level test without children also runs for `outer / inner`, because its children are unknown until its body runs. It is reported like any test.
- **Combining.** Several patterns select a test matching any of them. `-t:`, tags, and patterns all have to hold; `-t:` and tags look at top-level tests only, as today. A repeated `-t:` keeps its current behavior (the last one wins).
- **Ancestry fix.** A test nested three or more levels deep lost its outermost parents in its name, since it is registered after they finished. Tests now keep their full ancestry, so patterns can reach them.
- **Queue fix.** After a container runs, only the tests it registered are queued. Pattern selection needs this. The JUnit engine queues the same way; that fix is left out.
- **Warnings.** An unknown argument starting with `-` is reported on stderr, as is a known option missing its value.
  - A word directly after an unknown option is taken as its value and not used as a pattern. Otherwise `-u target/reports` meant for another framework would leave no test selected, and the run would pass.
  - The dropped word is named in the warning, since it may have been meant as a pattern.
  - One line, printed when a runner first receives UniTest suites. Worker runners, the sbt side of a forked run, and the JUnit engine stay quiet. Builds that pass options for another framework scope them with `Tests.Argument(framework, ...)`.
- Tests cover matching, parsing, warnings, and real suite runs with nested tests. Docs and the skill are updated in this PR, after #1225 merges.

## Alternatives and Why Not?

- **Match the whole name.** Plain words would need `*encode*`, and would differ from `-t:`.
- **Run every container to look for nested matches by their leaf name.** Runs the bodies of unrelated tests, since containers are not known in advance.
- **Fail on unknown options.** Breaks builds that pass options to several frameworks.
