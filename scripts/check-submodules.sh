#!/usr/bin/env bash
# Checks every submodule pointer against the plugin repo's main branch:
#   - ERROR (always fails): the pointer is not on main, e.g. someone committed a pointer to a local branch or to a PR
#     that has not been merged yet.
#   - BEHIND: the pointer is on main but main has moved on. A warning on a PR; with --release it fails and lists the
#     missing commits, so a release never ships stale plugins (alinha#203).
# Usage: scripts/check-submodules.sh [--release]
set -euo pipefail

release=0
case "${1:-}" in
  "") ;;
  --release) release=1 ;;
  *) echo "usage: $0 [--release]" >&2; exit 2 ;;
esac

fail=0
while read -r _ path; do
  # CI checks submodules out shallow; without full history of main the
  # ancestry check below gives false negatives once main moves on.
  if [[ "$(git -C "$path" rev-parse --is-shallow-repository)" == "true" ]]; then
    git -C "$path" fetch -q --unshallow origin main
  else
    git -C "$path" fetch -q origin main
  fi
  sha=$(git -C "$path" rev-parse HEAD)
  if ! git -C "$path" merge-base --is-ancestor "$sha" origin/main; then
    echo "ERROR  $path @ ${sha:0:8} is not on the plugin repo's main"
    fail=1
  elif [[ "$sha" == "$(git -C "$path" rev-parse origin/main)" ]]; then
    echo "ok     $path @ ${sha:0:8}"
  else
    missing=$(git -C "$path" log --oneline "$sha..origin/main")
    count=$(wc -l <<< "$missing" | tr -d ' ')
    if [[ $release -eq 1 ]]; then
      echo "ERROR  $path @ ${sha:0:8} is behind the plugin repo's main by $count commit(s):"
      fail=1
    else
      echo "WARN   $path @ ${sha:0:8} is behind the plugin repo's main by $count commit(s):"
    fi
    sed 's/^/         /' <<< "$missing"
  fi
done < <(git config -f .gitmodules --get-regexp '^submodule\..*\.path$')

exit $fail
