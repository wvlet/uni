#!/usr/bin/env bash
# Test bodies use braces: `test("name") { ... }`. scalafmt cannot rewrite the colon form
# `test("name"):` back to braces, so reject it here (plans/ keeps historical notes as-is).
set -euo pipefail
if git grep -nE '^[[:space:]]*(\*[[:space:]]*)?test\(.*\):[[:space:]]*(//.*)?$' -- '*.scala' '*.md' ':!plans/'; then
  echo "::error::Write tests as test(\"...\") { ... } instead of test(\"...\"):"
  exit 1
fi
