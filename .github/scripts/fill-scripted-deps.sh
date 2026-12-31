#!/usr/bin/env bash
#
# Downloads what the scripted tests of sbt-plugins/ resolve, after fill-sbt-deps.sh. Their builds
# resolve it only when the tests run.
set -euo pipefail
cd "$(dirname "$0")/../.."

.github/scripts/sbt-uni-scripted.sh
cd sbt-plugins
../sbt "sbtUniCrossProject/publishLocal; sbtUniCrossProject/scripted; \
  sbtUniJavadoc/publishLocal; sbtUniJavadoc/scripted; \
  jsenv/publishLocal; sbtUniPlaywright/publishLocal; sbtUniPlaywright/scripted"

../.github/scripts/report-sbt-downloads.sh
