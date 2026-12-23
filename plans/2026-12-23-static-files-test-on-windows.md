# Run StaticFilesTest on Windows

## Goals

- CI shows that `StaticFiles` refuses links on Windows, on both the JVM and Scala Native.

## Background

- The Windows job runs the tests on Scala Native only, and only for some changed files. The JVM's Windows behaviour was checked by reading code.
- Creating a symbolic link on Windows needs a permission. A directory junction doesn't, so it is the more likely link there.

## Design

- Lane: Express, CI and tests.
- A new test creates a junction to the parent of the root and expects a 404 through it.
- The Windows job also runs `StaticFilesTest` on the JVM, and starts when `StaticFiles` or its test changes.

## Alternatives and Why Not?

- A separate Windows job for the JVM: it would repeat the checkout and the sbt setup.
