#!/usr/bin/env bash
#
# Downloads what the CI jobs resolve through sbt into the Coursier cache, for the "sbt dependencies"
# workflow. When report-sbt-downloads.sh lists a file in a CI job of an unchanged build, add the
# command that resolves it here.
set -euo pipefail
cd "$(dirname "$0")/../.."

# `update` doesn't cover the compiler bridge (compile), the Scala.js linker, or scalafmt itself
./sbt "projectJVM/update; projectJS/update; projectNative/update; exampleUiGallery/update; \
  coreJVM/compile; Global/scalaJSLinkerImpl/fullClasspath; coreJVM/scalafmtCheck"
# Code format also checks these two builds, and the release publishes the plugins
(cd sbt-plugins && ../sbt "update; scalafmtCheckAll; scalafmtSbtCheck")
(cd examples/electron-app && ../../sbt scalafmtCheckAll)

# The builds of the scripted tests resolve their dependencies only when the tests run
.github/scripts/sbt-uni-scripted.sh
(cd sbt-plugins && ../sbt "sbtUniCrossProject/publishLocal; sbtUniCrossProject/scripted; \
  sbtUniJavadoc/publishLocal; sbtUniJavadoc/scripted; \
  jsenv/publishLocal; sbtUniPlaywright/publishLocal; sbtUniPlaywright/scripted")

# What the jobs would otherwise download, by the check that they use
.github/scripts/report-sbt-downloads.sh
