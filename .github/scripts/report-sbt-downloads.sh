#!/usr/bin/env bash
#
# Lists the dependencies that a CI job downloaded because the cache of the sbt-deps action lacked
# them. sbt doesn't log its downloads, and each one can fail the job with HTTP 429.
set -euo pipefail

marker="${RUNNER_TEMP}/sbt-deps-restored"
if [ ! -f "${marker}" ]; then
  echo "The sbt-deps action did not run"
  exit 0
fi
cache=~/.cache/coursier
if [ "${RUNNER_OS:-}" = Windows ]; then
  cache=~/AppData/Local/Coursier/Cache
fi
# By change time, since Coursier gives a file the modification time that the server reports
files=$(find "${cache}" -type f \( -name '*.jar' -o -name '*.pom' -o -name '*.xml' \) -cnewer "${marker}" | sort)
count=$(printf '%s' "${files}" | grep -c . || true)
echo "Downloaded dependencies: ${count}"
printf '%s\n' "${files}" | sed -n '1,200p'
