#!/usr/bin/env bash
# Fails if a PR adds a Flyway migration whose version is not greater than the highest one on origin/main, or
# changes or deletes one that is already there. Flyway runs with outOfOrder off, so a database that already applied
# a newer migration refuses to start when an older one shows up later. Run it at the root of the repository to
# check (the main repo or a plugin repo; pass the repository path as the first argument to check another one);
# it looks at every .../db/migration/... folder. An intentional change or removal is listed in
# migration-exceptions.txt next to this script, as the repository path argument (if any) followed by the file.
set -euo pipefail
exceptions="$(cd "$(dirname "$0")" && pwd)/migration-exceptions.txt"
prefix="${1:+${1%/}/}"
cd "${1:-$(dirname "$0")/..}"

if ! git rev-parse --verify --quiet origin/main >/dev/null; then
  echo "ERROR: origin/main not found (fetch it first: git fetch origin main)."
  exit 1
fi

pattern='(^|/)db/migration/.*/?V[0-9]+(\.[0-9]+)*__[^/]*\.sql$'
version_of() { basename "$1" | sed -E 's/^V([0-9]+(\.[0-9]+)*)__.*/\1/'; }

on_main=$(git ls-tree -r --name-only origin/main | grep -E "$pattern" || true)
highest=""
while IFS= read -r file; do
  [[ -n "$file" ]] || continue
  version=$(version_of "$file")
  if [[ -z "$highest" || "$version" -gt "$highest" ]] 2>/dev/null; then highest="$version"; fi
done <<< "$on_main"

fail=0
while IFS=$'\t' read -r status file; do
  [[ -n "$file" ]] || continue
  [[ "$file" =~ $pattern ]] || continue
  case "$status" in
    A)
      version=$(version_of "$file")
      if [[ -n "$highest" ]] && ! [[ "$version" -gt "$highest" ]]; then
        echo "ERROR: $file has version $version, not greater than V$highest, already on main. Rename it above V$highest."
        fail=1
      fi
      ;;
    *)
      if grep -qxF "$prefix$file" "$exceptions" 2>/dev/null; then continue; fi
      echo "ERROR: $file is already on main and cannot be changed or deleted. Add a new migration instead."
      fail=1
      ;;
  esac
done < <(git diff --name-status --no-renames --diff-filter=ADMT origin/main...HEAD)

[[ $fail -eq 0 ]] || exit 1
echo "ok -- new migrations come after the ones on main"
