#!/bin/sh
# Checks the database roles of the deployment on the real thing: the postgres service of docker-compose.prod.yml with
# its init scripts, then the core migrations as the owner (what Flyway does). Asserts that the runtime role alinha_app
#   - exists with the password the stack gives it, and no other password works,
#   - is a plain login role (not superuser, no createdb/createrole),
#   - cannot create tables or change/delete audit.audit_event (RNF04), but can read it.
# (Connects over the network address: the image trusts 127.0.0.1.) CI runs it; locally: sh deploy/postgres/test-roles.sh (needs Docker Compose).
set -eu
cd "$(dirname "$0")/.."
. ./ci-env.sh

COMPOSE="docker compose --project-name alinha-roles-test -f docker-compose.prod.yml"
down() { $COMPOSE down --volumes --remove-orphans -t 0 >/dev/null 2>&1 || true; }
trap down EXIT
down

$COMPOSE up -d --wait --wait-timeout 120 postgres >/dev/null
owner() { $COMPOSE exec -T postgres psql -v ON_ERROR_STOP=1 -U alinha -d alinha -At "$@"; }
runtime() { $COMPOSE exec -T -e PGPASSWORD="$1" postgres psql -v ON_ERROR_STOP=1 -h postgres -U alinha_app -d alinha -At -c "$2"; }

failures=0
expect_ok() { label="$1"; shift; if "$@" >/dev/null 2>&1; then echo "ok   $label"; else echo "FAIL $label"; failures=$((failures + 1)); fi; }
expect_denied() { label="$1"; shift; if "$@" >/dev/null 2>&1; then echo "FAIL $label: allowed"; failures=$((failures + 1)); else echo "ok   $label: denied"; fi; }

# Flyway as the owner: the same SQL files, in version order.
for f in $(ls ../backend/core/src/main/resources/db/migration/core/*.sql | sort); do
  $COMPOSE exec -T postgres psql -v ON_ERROR_STOP=1 -q -U alinha -d alinha <"$f" >/dev/null
done
echo "ok   core migrations apply as the owner"

flags=$(owner -c "select rolsuper::text || rolcreatedb::text || rolcreaterole::text || rolcanlogin::text from pg_roles where rolname = 'alinha_app'")
if [ "$flags" = "falsefalsefalsetrue" ]; then echo "ok   alinha_app is a plain login role"
else echo "FAIL alinha_app role flags: $flags"; failures=$((failures + 1)); fi
expect_ok "alinha_app connects with ALINHA_APP_DB_PASSWORD" runtime "$ALINHA_APP_DB_PASSWORD" "select 1"
expect_denied "alinha_app connects with the owner's password" runtime "$POSTGRES_PASSWORD" "select 1"
expect_ok "alinha_app reads audit.audit_event" runtime "$ALINHA_APP_DB_PASSWORD" "select count(*) from audit.audit_event"
expect_denied "alinha_app updates audit.audit_event" runtime "$ALINHA_APP_DB_PASSWORD" "update audit.audit_event set actor = 'x'"
expect_denied "alinha_app deletes from audit.audit_event" runtime "$ALINHA_APP_DB_PASSWORD" "delete from audit.audit_event"
expect_denied "alinha_app creates a table" runtime "$ALINHA_APP_DB_PASSWORD" "create table core.evil (id int)"
expect_denied "alinha_app creates a role" runtime "$ALINHA_APP_DB_PASSWORD" "create role evil"

if [ "$failures" -gt 0 ]; then echo "$failures check(s) failed"; exit 1; fi
echo "All database role checks passed"
