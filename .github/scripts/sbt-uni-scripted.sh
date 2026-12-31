#!/usr/bin/env bash
#
# Publishes Uni locally and runs the scripted tests of sbt-uni against it.
set -euo pipefail
cd "$(dirname "$0")/../.."

./sbt "coreJVM/publishLocal; uniJVM/publishLocal; coreJS/publishLocal; uniJS/publishLocal"
UNI_VERSION=$(./sbt "print uniJVM/version" 2>/dev/null | sed 's/\x1b\[[0-9;]*m//g' | grep -E '^[0-9]' | tail -1 | tr -d '[:space:]')
export UNI_VERSION
echo "UNI_VERSION=${UNI_VERSION}"
cd sbt-plugins
../sbt "sbtUni/publishLocal; sbtUni/scripted"
