#!/bin/sh
# The job consumer image installs only hashed requirements files (#224):
#   requirements.txt            the consumer's runtime dependencies, exported from its uv.lock
#   requirements-test.txt       the same plus the test tools, which CI installs
#   requirements-providers.txt  what the provider workers (plugins/provider/<id>/worker) declare, compiled under the
#                               consumer's pins. Providers are discovered; a new dependency or a pointer update that
#                               changes one needs --write.
# Without arguments: fails when uv.lock is out of date or a file differs from a fresh export. With --write: writes
# the files again, keeping the comment at the top of each. Existing provider pins are kept while they still satisfy
# the declared ranges. Needs uv; the version that generates the files is the one below.
set -eu

UV_VERSION=0.9.5
mode=${1:-check}

cd "$(dirname "$0")/.."
root=$(pwd)

provider_projects=
for provider in plugins/provider/*/; do
  if [ -z "$(ls -A "$provider")" ]; then
    echo "::error::$provider is empty: run git submodule update --init --recursive." >&2
    exit 1
  fi
  # A provider without a worker package is skipped, as in the image.
  if [ -f "$provider/worker/pyproject.toml" ]; then
    provider_projects="$provider_projects $root/${provider}worker/pyproject.toml"
  fi
done

cd workers/job_consumer
pinned_uv() { uv tool run "uv@$UV_VERSION" "$@"; }
if [ "$mode" = --write ]; then pinned_uv lock; else pinned_uv lock --check; fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
status=0

# Pins and hashes only.
pins() { grep -v '^ *#' "$1" || true; }

compare_or_write() { # <file> <fresh export>
  if [ "$mode" = --write ]; then
    { sed '/^[^#]/,$d' "$1"; cat "$2"; } >"$work/new"
    cat "$work/new" >"$1"
  else
    pins "$1" >"$work/old"
    pins "$2" >"$work/fresh"
    if ! diff -u "$work/old" "$work/fresh"; then
      echo "::error::workers/job_consumer/$1 is out of date: run scripts/check-worker-requirements.sh --write."
      status=1
    fi
  fi
}

export_lock() { # <file> [export option...]
  file=$1
  shift
  pinned_uv export --frozen --no-emit-project --no-header --format requirements-txt "$@" >"$work/export"
  compare_or_write "$file" "$work/export"
}

export_lock requirements.txt
export_lock requirements-test.txt --extra test

: >"$work/providers"
if [ -n "$provider_projects" ]; then
  # The current file seeds the output, so uv keeps its pins instead of taking every new release.
  cp requirements-providers.txt "$work/providers"
  # shellcheck disable=SC2086 # one argument per project
  pinned_uv pip compile --quiet --generate-hashes --universal --python-version 3.12 --no-header --no-annotate \
    --constraint requirements.txt $provider_projects -o "$work/providers" >/dev/null
fi
compare_or_write requirements-providers.txt "$work/providers"

exit "$status"
