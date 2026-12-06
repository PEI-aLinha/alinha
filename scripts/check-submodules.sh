#!/usr/bin/env bash
# Fails if any submodule points to a commit that is not on the plugin repo's
# main branch (e.g. someone committed a pointer to a local branch or to a PR
# that has not been merged yet).
# Also fails if a pointer moves to a commit that does not contain the one on the
# base branch (an older commit can be on main too), or if a migration of that
# commit was removed, renamed or edited: Flyway then refuses to start the app on
# an existing database. Intentional migration changes are listed, one path per
# line, in scripts/migration-exceptions.txt. An intentional pointer rollback is
# listed there too, as 'pointer <path> <full sha of the target commit>'.
# A pointer behind its plugin's main is stale: the release would ship old plugins (#203). With --release that fails
# and lists the commits it misses; otherwise it is a warning, so pull requests are not blocked by a plugin that
# merged meanwhile.
# The base is POINTER_BASE (default origin/main); only changes since the merge
# base with it are judged.
set -euo pipefail
cd "$(dirname "$0")/.."

release=0
case "${1:-}" in
  --release) release=1 ;;
  '') ;;
  *) echo "usage: $0 [--release]"; exit 2 ;;
esac

base_ref=${POINTER_BASE:-origin/main}
if ! base=$(git merge-base "$base_ref" HEAD 2>/dev/null); then
  echo "ERROR  base revision '$base_ref' not found (fetch it first, or set POINTER_BASE)."
  exit 1
fi
exceptions=scripts/migration-exceptions.txt

# Migrations of the base pointer that the new pointer no longer has unchanged.
changed_migrations() {
  local path=$1 old=$2 new=$3 file
  git -C "$path" diff --name-only --diff-filter=MDT --no-renames "$old" "$new" -- '*/db/migration/V*.sql' '*/db/migration/*/V*.sql' |
    while IFS= read -r file; do
      grep -qxF "$path/$file" "$exceptions" 2>/dev/null || echo "$path/$file"
    done
}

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
    continue
  fi
  old=$(git ls-tree "$base" -- "$path" | awk '{print $3}')
  # The comparisons below need the base pointer's commit, which a shallow or partial clone may not have.
  if [[ -n "$old" ]] && ! git -C "$path" cat-file -e "$old^{commit}" 2>/dev/null; then
    git -C "$path" fetch -q origin "$old" 2>/dev/null || true
    if ! git -C "$path" cat-file -e "$old^{commit}" 2>/dev/null; then
      echo "ERROR  $path: ${old:0:8}, the pointer on the base branch, cannot be fetched from the plugin repo"
      fail=1
      continue
    fi
  fi
  if [[ -n "$old" ]] && ! git -C "$path" merge-base --is-ancestor "$old" "$sha" &&
    ! grep -qxF "pointer $path $sha" "$exceptions" 2>/dev/null; then
    echo "ERROR  $path @ ${sha:0:8} does not contain ${old:0:8}, the pointer on the base branch"
    echo "       Intentional rollback: add 'pointer $path $sha' to $exceptions"
    fail=1
    continue
  fi
  changed=""
  # In a condition, so that a failing git diff is reported instead of ending the script silently (set -e).
  if [[ -n "$old" ]] && ! changed=$(changed_migrations "$path" "$old" "$sha"); then
    echo "ERROR  $path: cannot compare the migrations of ${old:0:8} and ${sha:0:8} (git diff failed)"
    fail=1
    continue
  fi
  if [[ -n "$changed" ]]; then
    while IFS= read -r file; do
      echo "ERROR  $file was removed, renamed or edited since ${old:0:8}"
    done <<< "$changed"
    fail=1
    continue
  fi
  missing=$(git -C "$path" log --oneline --no-decorate "$sha..origin/main")
  if [[ -n "$missing" ]]; then
    if [[ $release -eq 1 ]]; then
      echo "ERROR  $path @ ${sha:0:8} is behind the plugin's main; the release would miss:"
      sed 's/^/         /' <<< "$missing"
      fail=1
      continue
    fi
    echo "WARN   $path @ ${sha:0:8} is behind the plugin's main ($(wc -l <<< "$missing" | tr -d ' ') commit(s))"
    continue
  fi
  echo "ok     $path @ ${sha:0:8}"
done < <(git config -f .gitmodules --get-regexp '^submodule\..*\.path$')

exit $fail
