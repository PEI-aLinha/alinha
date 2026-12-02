#!/bin/sh
# The job consumer's hashed requirements files are exports of its uv.lock: the image installs requirements.txt and CI
# tests with requirements-test.txt. Fails when uv.lock is out of date or a file differs from a fresh export, as after a
# dependency bump that did not regenerate them (#224). The command to regenerate is at the top of each file.
set -eu

cd "$(dirname "$0")/../workers/job_consumer"
uv lock --check

fresh=$(mktemp)
pinned=$(mktemp)
trap 'rm -f "$fresh" "$pinned"' EXIT
status=0

check() { # <file> [export option...]
  file=$1
  shift
  # Pins and hashes only: the comments (header, "via") differ between uv versions.
  uv export --frozen --no-emit-project --no-header --format requirements-txt "$@" | grep -v '^ *#' >"$fresh"
  grep -v '^ *#' "$file" >"$pinned"
  if ! diff -u "$pinned" "$fresh"; then
    echo "::error::workers/job_consumer/$file does not match uv.lock: regenerate it (see its header)."
    status=1
  fi
}

check requirements.txt
check requirements-test.txt --extra test
exit "$status"
