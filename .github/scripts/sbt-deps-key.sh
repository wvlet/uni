#!/usr/bin/env bash
#
# Prints a hash of what decides the dependencies of the sbt builds, for the key of their cache
# (.github/actions/sbt-deps). Most edits of a build file change no dependency, and each new key
# stores the whole cache again, so only lines that can name a version, a module, or a platform count.
set -euo pipefail
cd "$(dirname "$0")/../.."

{
  git ls-files -- '*.sbt' | LC_ALL=C sort | while IFS= read -r file; do
    echo "${file}"
    grep -vE '^[[:space:]]*//' "${file}" | grep -iE '%|version|scala|platform|resolver' || true
  done
  git ls-files -- '*build.properties' | LC_ALL=C sort | while IFS= read -r file; do
    cat "${file}"
  done
  # The commands that resolve the dependencies, in the scripted tests too
  cat .scalafmt.conf .github/scripts/{fill-sbt-deps,fill-scripted-deps,sbt-uni-scripted}.sh
  git ls-files -z -- 'sbt-plugins/*/sbt-test/*/test' | LC_ALL=C sort -z | xargs -0 cat
} | tr -d '\r' | git hash-object --stdin
