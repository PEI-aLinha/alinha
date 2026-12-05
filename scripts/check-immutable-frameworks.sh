#!/usr/bin/env bash
# Fails if a PR adds, modifies, deletes or renames a file inside a released framework version (RNF18).
# Released versions are listed in frameworks/RELEASES (one framework/vN per line).
# Every list main has ever had counts (full history needed): unlisting a version stops new assessments only, and the
# ones already pinned to it still read its folder, so it stays protected. The PR's own list is never read.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! git rev-parse --verify --quiet origin/main >/dev/null; then
  echo "ERROR: origin/main not found (fetch it first: git fetch origin main)."
  exit 1
fi

if [[ "$(git rev-parse --is-shallow-repository)" == "true" ]]; then
  echo "ERROR: shallow clone: the history of frameworks/RELEASES is needed (git fetch --unshallow)."
  exit 1
fi

revisions=$(git log --first-parent --format=%H origin/main -- frameworks/RELEASES)
released=$(for revision in $revisions; do
  git show "$revision:frameworks/RELEASES" 2>/dev/null || true # the commit that deleted the file
done | grep -E '^[^#[:space:]]' | sed 's/[[:space:]]*$//' | sort -u || true)
if [[ -z "$released" ]]; then
  echo "No released versions on main -- nothing to protect."
  exit 0
fi

changed=$(git diff --name-only --diff-filter=AMDT --no-renames origin/main...HEAD -- frameworks/)

fail=0
while IFS= read -r version; do
  while IFS= read -r file; do
    case "$file" in
      "frameworks/$version/"*)
        echo "ERROR: $file belongs to released version '$version'. Create a new vN/ folder instead (RNF18)."
        fail=1
        ;;
    esac
  done <<< "$changed"
done <<< "$released"

[[ $fail -eq 0 ]] || exit 1
echo "ok -- released framework versions are unchanged"
