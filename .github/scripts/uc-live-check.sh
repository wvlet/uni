#!/usr/bin/env bash
# Writes external Delta tables through a running open-source Unity Catalog server
# (UnityCatalogLiveTest), then reads them back with the UC CLI when UC_CLI is set.
#
#   UC_URI          the server (default http://127.0.0.1:8080)
#   UC_LOCAL_ROOT   a folder that the server, the test, and UC_CLI share (default: a new temp folder)
#   UC_S3_ENDPOINT  S3-compatible storage for the S3 leg, such as versitygw; with
#   UC_S3_BUCKET, UC_S3_ACCESS_KEY, UC_S3_SECRET_KEY.
#                   The server needs UC_SERVER_CREDENTIAL_ENCRYPTION_KEY and
#                   UC_SERVER_S3_COMPATIBLE_STORAGE_STATIC_KEY_VENDING=static-key.
#   UC_CLI          a command that runs `bin/uc`, such as `docker exec uc bin/uc`
#
# Run from the repository root. Keys are passed in JSON bodies and never printed.
set -euo pipefail

UC_URI="${UC_URI:-http://127.0.0.1:8080}"
API="${UC_URI}/api/2.1/unity-catalog"
UC_LOCAL_ROOT="${UC_LOCAL_ROOT:-$(mktemp -d)}"

export UNI_UC_TEST_URI="${UC_URI}"
export UNI_UC_TEST_LOCAL_ROOT="file://${UC_LOCAL_ROOT}"

# POST a JSON body. An existing object is fine (OSS Unity Catalog answers 400 with an
# *_ALREADY_EXISTS code), so the script can run again.
resp=$(mktemp)
post() {
  local status
  status=$(curl -s -o "${resp}" -w '%{http_code}' -X POST "${API}/$1" \
    -H 'content-type: application/json' --data-binary @-)
  [ "${status}" = 200 ] && return 0
  grep -q '"error_code":"[A-Z_]*ALREADY_EXISTS"' "${resp}" && return 0
  echo "POST $1 failed with HTTP ${status}" >&2
  python3 -I -c 'import json,sys; d=json.load(open(sys.argv[1])); print(d.get("error_code"), d.get("message"))' \
    "${resp}" >&2 || true
  exit 1
}

if [ -n "${UC_S3_ENDPOINT:-}" ]; then
  python3 -I -c 'import json,os; print(json.dumps({"name": "uni_live_s3", "purpose": "STORAGE",
    "s3_compatible_access_key": {"access_key_id": os.environ["UC_S3_ACCESS_KEY"],
                                 "secret_access_key": os.environ["UC_S3_SECRET_KEY"]}}))' \
    | post credentials
  python3 -I -c 'import json,os; print(json.dumps({"name": "uni_live_s3",
    "url": "s3://%s/uc" % os.environ["UC_S3_BUCKET"], "credential_name": "uni_live_s3",
    "endpoint": os.environ["UC_S3_ENDPOINT"], "path_style_access": True}))' \
    | post external-locations
  export UNI_UC_TEST_S3_ROOT="s3://${UC_S3_BUCKET}/uc"
  export UNI_UC_TEST_S3_CONDITIONAL_WRITES=true
fi

if [ -z "${UC_CLI:-}" ]; then
  ./sbt "uniJVM/testOnly wvlet.uni.cloud.unity.UnityCatalogLiveTest"
  exit 0
fi

# Keep the tables, read each with the UC CLI (Delta Kernel), then drop them. Files at a local root
# are deleted; objects stay in the bucket, which CI discards with the runner.
log=$(mktemp)
trap 'rm -f "${resp}" "${log}"' EXIT
UNI_UC_TEST_KEEP=true ./sbt "uniJVM/testOnly wvlet.uni.cloud.unity.UnityCatalogLiveTest" 2>&1 \
  | tee "${log}"
kept=$(sed 's/\x1b\[[0-9;]*m//g' "${log}" | sed -n 's/.*Kept \([^ ]*\) at \([^ ]*\).*/\1 \2/p')
if [ -z "${kept}" ]; then
  echo "UnityCatalogLiveTest kept no tables to read" >&2
  exit 1
fi
status=0
while read -r table location; do
  echo "Reading ${table} with the UC CLI"
  if out=$(${UC_CLI} --server "${UC_URI}" table read --full_name "${table}" 2>&1); then
    echo "${out}" | grep -v '^WARNING' || true
    # The last write is an Overwrite with the single row (20, us)
    if ! echo "${out}" | grep -q '│20 .*│us '; then
      echo "The UC CLI read unexpected rows from ${table}" >&2
      status=1
    fi
  else
    echo "${out}" | grep -v '^WARNING' >&2 || true
    echo "The UC CLI failed to read ${table}" >&2
    status=1
  fi
  schema="${table%.*}"
  curl -s -o /dev/null -X DELETE "${API}/tables/${table}"
  curl -s -o /dev/null -X DELETE "${API}/schemas/${schema}?force=true"
  case "${location}" in
    file:*)
      # The test writes each table at <root>/<schema name>/events
      dir="${location#file://}"
      rm -r "${dir%/events}"
      ;;
  esac
done <<< "${kept}"
exit "${status}"
