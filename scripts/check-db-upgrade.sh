#!/usr/bin/env bash
# Fails if the database of an earlier release does not upgrade to this commit, as a deploy upgrades production.
#   scripts/check-db-upgrade.sh [--to <ref>] <release tag>...
# CI starts from a fresh database for every test, so it never sees what only an upgrade hits: a migration older than
# one already applied (the 0.1.1/0.1.2 deploys crashed on that), a merged migration edited or removed, one that
# fails on the old schema, or an upgraded schema that differs from a fresh install (a late migration applied in
# another order than on a new database).
# A fresh PostgreSQL (the production image and init script) is migrated with the target's migrations; its schema is
# the reference. Then, for each tag, another one is migrated with that release's migrations and Flyway, then with the
# target's, using the app's own Flyway settings, and its schema (pg_dump --schema-only) must equal the reference.
# Migrations come from git objects (the core's and every plugin pointer's), so the working tree is never touched.
# Needs docker. A plugin commit that is missing locally is fetched from its origin.
set -euo pipefail
cd "$(dirname "$0")/.."

readonly PG_READY_TIMEOUT_S=60
readonly APP_YML=backend/app/src/main/resources/application.yml
readonly LOCKFILE=backend/app/gradle.lockfile
readonly PROD_COMPOSE=deploy/docker-compose.prod.yml
readonly ROLE_INIT=deploy/postgres/init/01-app-role.sh
readonly MIGRATIONS='/src/main/resources/db/migration/.+\.sql$'
# Password of the throwaway database, random per run so none sits in the code.
PG_PASSWORD=$(openssl rand -hex 16)
readonly PG_PASSWORD

TO=HEAD
if [[ "${1:-}" == "--to" ]]; then
  TO="${2:?--to needs a ref}"
  shift 2
fi
if [[ $# -eq 0 ]]; then
  echo "Usage: $0 [--to <ref>] <release tag>..."
  exit 1
fi

WORK=$(mktemp -d)
NET="alinha-upgrade-$$"
PG="alinha-upgrade-pg-$$"
PG_FRESH="alinha-upgrade-fresh-$$"
cleanup() {
  docker rm -f "$PG" "$PG_FRESH" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

# Version of flyway-core in the app's lockfile at <ref>: the Flyway the app runs.
flyway_version() {
  local version
  version=$(git show "$1:$LOCKFILE" | grep -oE '^org\.flywaydb:flyway-core:[0-9.]+' | cut -d: -f3 || true)
  if ! [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "ERROR: no flyway-core version in $LOCKFILE at $1 (found '$version')" >&2
    exit 1
  fi
  echo "$version"
}

# true when the app at <ref> sets spring.flyway.out-of-order (the only Flyway option it changes besides locations).
out_of_order() {
  if git show "$1:$APP_YML" | grep -qE '^ +out-of-order: *true'; then echo true; else echo false; fi
}

# Writes the migrations of repo <dir> at <commit> into <out>, under their db/migration/ path.
export_repo() {
  local dir="$1" commit="$2" out="$3" file target
  while IFS= read -r file; do
    target="$out/${file#*/db/migration/}"
    if [[ -e "$target" ]]; then
      echo "ERROR: two repositories ship ${file#*/db/migration/}"
      exit 1
    fi
    mkdir -p "$(dirname "$target")"
    git -C "$dir" show "$commit:$file" >"$target"
  done < <(git -C "$dir" ls-tree -r --name-only "$commit" | grep -E "$MIGRATIONS" || true)
}

# Writes the migrations of the core and of every plugin pointer at <ref> into <out>.
export_migrations() {
  local ref="$1" out="$2" sha path
  mkdir -p "$out"
  export_repo . "$ref" "$out"
  while read -r sha path; do
    if [[ ! -e "$path/.git" ]]; then
      echo "ERROR: submodule $path (pointer at $ref) is not initialised: git submodule update --init"
      exit 1
    fi
    if ! git -C "$path" cat-file -e "$sha^{commit}" 2>/dev/null; then
      git -C "$path" fetch --quiet --depth=1 origin "$sha"
    fi
    export_repo "$path" "$sha" "$out"
  done < <(git ls-tree -r "$ref" | awk '$2 == "commit" { print $3, $4 }')
}

# Starts PostgreSQL container <name> as production does. Returns non-zero on failure.
start_postgres() {
  local name="$1" image
  image=$(git show "$TO:$PROD_COMPOSE" | sed -n '/^  postgres:/,/^  [a-z]/p' | grep -m1 -oE 'image: *[^ ]+' | sed 's/image: *//' || true)
  # A plain name:tag only: an interpolated ${VAR} here would make the check run on another PostgreSQL than production.
  if ! [[ "$image" =~ ^[a-z0-9][a-z0-9./_-]*:[A-Za-z0-9._-]+$ ]]; then
    echo "ERROR: cannot read the postgres image of $PROD_COMPOSE at $TO (found '$image')"
    return 1
  fi
  docker run -d --quiet --name "$name" --network "$NET" \
    -e POSTGRES_DB=alinha -e POSTGRES_USER=alinha -e POSTGRES_PASSWORD="$PG_PASSWORD" \
    "$image" >/dev/null || return 1
  # TCP only answers once initdb is over and the server restarted (as the production healthcheck).
  local waited=0
  until docker exec "$name" pg_isready -q -h 127.0.0.1 -U alinha -d alinha; do
    if (( waited >= PG_READY_TIMEOUT_S )); then
      echo "ERROR: PostgreSQL not ready after ${PG_READY_TIMEOUT_S}s"
      docker logs "$name" 2>&1 | tail -20
      return 1
    fi
    sleep 1
    waited=$((waited + 1))
  done
  # The production init script (docker-entrypoint-initdb.d there), run through exec: a bind-mounted script is not
  # executable on every docker host.
  git show "$TO:$ROLE_INIT" | docker exec -i -e POSTGRES_USER=alinha -e POSTGRES_DB=alinha \
    -e ALINHA_APP_DB_PASSWORD="$PG_PASSWORD" "$name" sh >/dev/null
}

# Runs `flyway migrate` on container <name> with the migrations in <dir>, the Flyway of <ref> and its out-of-order
# setting.
migrate() {
  local ref="$1" dir="$2" name="$3" version
  version=$(flyway_version "$ref")
  chmod -R a+rX "$dir"
  docker run --rm --network "$NET" -v "$dir:/flyway/sql:ro" "flyway/flyway:$version" \
    -url="jdbc:postgresql://$name:5432/alinha" -user=alinha -password="$PG_PASSWORD" \
    -locations=filesystem:/flyway/sql -outOfOrder="$(out_of_order "$ref")" migrate \
    >"$WORK/flyway.log" 2>&1 || {
      grep -vE "^(Flyway|See release notes|Database:|Successfully validated|Current version|Schema version|Migrating schema|Successfully applied|Creating Schema History|  *$)" "$WORK/flyway.log" || true
      return 1
    }
}

# The schema of container <name> without what changes from one dump to the next (comments, settings, the random
# \restrict key of pg_dump 17.6+), into <out>.
schema_dump() {
  local name="$1" out="$2"
  docker exec "$name" pg_dump -U alinha -d alinha --schema-only >"$WORK/raw.sql" || return 1
  grep -vE '^(--|SET |SELECT pg_catalog\.set_config|\\(un)?restrict |$)' "$WORK/raw.sql" >"$out" || true
}

# Migration files of <from> that <to> no longer ships. Flyway only lists those as "Future" and does not fail.
removed_migrations() {
  comm -23 <(find "$1" -name '*.sql' -exec basename {} \; | sort) <(find "$2" -name '*.sql' -exec basename {} \; | sort)
}

# Upgrades a database at <tag> to the target and compares its schema with the fresh install's.
check_tag() {
  local tag="$1" from="$WORK/from/$1" removed
  removed=$(removed_migrations "$from" "$WORK/target") || return 1
  if [[ -n "$removed" ]]; then
    echo "ERROR: migrations of $tag were removed:"
    echo "$removed"
    echo "       A merged migration must never be edited or removed (CLAUDE.md, Data): add a new one."
    return 1
  fi
  start_postgres "$PG" || return 1
  if ! migrate "$tag" "$from" "$PG"; then
    echo "ERROR: the migrations of $tag do not apply to an empty database"
    return 1
  fi
  if ! migrate "$TO" "$WORK/target" "$PG"; then
    echo "ERROR: a database at $tag does not upgrade (Flyway output above)."
    echo "       A merged migration must never be edited or removed (CLAUDE.md, Data): add a new one."
    return 1
  fi
  schema_dump "$PG" "$WORK/upgraded.sql" || return 1
  if ! diff -u "$WORK/fresh.sql" "$WORK/upgraded.sql"; then
    echo "ERROR: a database upgraded from $tag differs from a fresh install (diff above: - fresh, + upgraded)."
    echo "       A late migration depends on, or conflicts with, one that sorts after it (CLAUDE.md, Data)."
    return 1
  fi
}

# Checked here, outside the `if`s below, where set -e would not stop on them.
flyway_version "$TO" >/dev/null
for tag in "$@"; do flyway_version "$tag" >/dev/null; done
export_migrations "$TO" "$WORK/target"
for tag in "$@"; do export_migrations "$tag" "$WORK/from/$tag"; done
docker network create "$NET" >/dev/null

echo "== fresh install of $(git rev-parse --short "$TO")"
start_postgres "$PG_FRESH"
if ! migrate "$TO" "$WORK/target" "$PG_FRESH"; then
  echo "ERROR: the migrations of $TO do not apply to an empty database"
  exit 1
fi
schema_dump "$PG_FRESH" "$WORK/fresh.sql"
docker rm -f "$PG_FRESH" >/dev/null

failed=0
for tag in "$@"; do
  echo "== $tag -> $(git rev-parse --short "$TO")"
  if check_tag "$tag"; then
    echo "OK: $tag upgrades to the same schema as a fresh install"
  else
    failed=1
  fi
  docker rm -f "$PG" >/dev/null 2>&1 || true
done
exit "$failed"
