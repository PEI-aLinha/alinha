#!/bin/sh
# Checks the database roles of the deployment on the real thing: the postgres service of docker-compose.prod.yml with
# its init scripts, then the core migrations as a non-superuser with CREATEROLE (a managed database) and as the owner
# (what Flyway does here). Asserts that the non-superuser path leaves no way into alinha_audit_admin, and that the
# runtime role alinha_app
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

MIGRATIONS=$(ls ../backend/core/src/main/resources/db/migration/core/*.sql | sort)

# A managed database gives Flyway a non-superuser with CREATEROLE, not a superuser. Run first, in a database of its own,
# so that this user creates alinha_audit_admin itself and holds it the way PostgreSQL then grants it (ADMIN only, no
# SET or INHERIT): the migrations must switch on what they need and leave the membership as they found it.
owner -c "create role alinha_migrator login createrole nosuperuser" >/dev/null
owner -c "create database alinha_nonsuper owner alinha_migrator" >/dev/null
migrator() { $COMPOSE exec -T postgres psql -v ON_ERROR_STOP=1 -q -U alinha_migrator -d alinha_nonsuper "$@"; }
for f in $MIGRATIONS; do
  if ! migrator <"$f" >/dev/null; then echo "FAIL core migrations as a non-superuser: $f"; failures=$((failures + 1)); break; fi
done
[ "$failures" -eq 0 ] && echo "ok   core migrations apply as a non-superuser with CREATEROLE"
left=$(migrator -At -c "select pg_has_role(current_user, 'alinha_audit_admin', 'set')::text || pg_has_role(current_user, 'alinha_audit_admin', 'usage')::text")
if [ "$left" = "falsefalse" ]; then echo "ok   the non-superuser cannot act as alinha_audit_admin afterwards"
else echo "FAIL the non-superuser keeps SET or INHERIT on alinha_audit_admin: $left"; failures=$((failures + 1)); fi
migrator -c "insert into audit.audit_event (id, tenant_id, actor, action, entity_type, entity_id, occurred_at)
  values (gen_random_uuid(), gen_random_uuid(), 'user-1', 'x', 'x', 'x', now() - interval '2 years')" >/dev/null
replaced=$(migrator -At -c "select prosrc like '%consultant%' and pg_get_userbyid(proowner) = 'alinha_audit_admin' from pg_proc where proname = 'anonymise_actors'")
if [ "$replaced" = "t" ]; then echo "ok   anonymise_actors is the latest version, owned by alinha_audit_admin"
else echo "FAIL anonymise_actors was not replaced or changed owner: $replaced"; failures=$((failures + 1)); fi
kept=$(migrator -At -c "select count(*) from pg_auth_members where roleid = 'alinha_audit_admin'::regrole and member = current_user::regrole and admin_option and not inherit_option and not set_option")
if [ "$kept" = "1" ]; then echo "ok   the non-superuser keeps only its ADMIN membership"
else echo "FAIL the non-superuser's memberships of alinha_audit_admin changed: $kept ADMIN-only grants"; failures=$((failures + 1)); fi
expect_denied "the non-superuser sets role alinha_audit_admin" migrator -c "set role alinha_audit_admin"
expect_denied "the non-superuser rewrites actor" migrator -c "update audit.audit_event set actor = 'anon-$(printf '%032d' 0)'"

# Flyway as the owner: the same SQL files, in version order.
for f in $MIGRATIONS; do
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
