# ADR 0014 — Flyway applies late migrations out of order

- **Status:** proposed
- **Date:** 2026-12-05
- **Issues:** #323 (the 0.1.1/0.1.2 deploys crashed on start)
- **Refs:** `backend/app/src/main/resources/application.yml` (`spring.flyway.out-of-order`),
  `scripts/check-db-upgrade.sh`, CI job `db-upgrade`, `.github/workflows/deploy.yml` (job `record`), ADR 0001

## Context
One Flyway history covers the core and every plugin. Plugins live in separate repositories (ADR 0001) and name their
migrations `V<yyyyMMddHHmmss>__<pkg>_<description>.sql`, so versions never collide. The timestamp is when the
migration was written, not when it reached `main`: a plugin branch merged late brings a version older than migrations
production already applied. In 0.1.2, `V20261126120000__riskassets_inventory.sql` arrived after
`V20261128233000__organization_task.sql` was applied. With Flyway's default, `validate` fails with "Detected resolved
migration not applied to database" and the app does not start; that broke the 0.1.1 and 0.1.2 deploys.

CI never saw it: every test migrates an empty database, where all migrations apply in version order.

## Decision
- **`spring.flyway.out-of-order: true`.** A migration older than the latest applied one is applied at the next
  start instead of failing it. Checksum changes, duplicate versions and failed migrations still fail as before.
- **Rule: a migration may not depend on one that sorts after it**, and it stays within its own schema (the plugin's,
  or `core`/`audit` for the core). An empty database applies migrations in version order, an upgraded one in the order
  they reached it; the rule makes both orders end in the same schema. Recorded in CLAUDE.md, "Data".
- **CI checks it on the upgrade path.** The `db-upgrade` job (`scripts/check-db-upgrade.sh`) migrates a database with
  each release production may run, then with the PR's migrations, and fails unless the result has exactly the schema
  (`pg_dump --schema-only`) of an empty database migrated with the PR. It also fails on an edited or removed merged
  migration.
- **CI knows production's release from deployed state.** After each deploy, `deploy.yml` records a GitHub deployment
  (environment `production-release`, ref `vX.Y.Z`, status success or failure). `db-upgrade` checks every release
  attempted since the last successful one and the latest tag. No successful record fails the job.

## Consequences
- (+) A plugin can merge a migration written before someone else's without renaming it, and a merged migration is
  never edited (CLAUDE.md, "Data").
- (+) A late migration that would leave a different schema than a fresh install fails in the PR, not in production.
- (−) Irreversible in practice: once production has an out-of-order row in `flyway_schema_history`, turning the option
  off makes `validate` fail on it.
- (−) A wrong timestamp (copied from another file, say) is no longer caught by Flyway at deploy. Only the schema
  comparison against the releases production may run catches its effects, and only when they change the schema.
- (−) The schema comparison covers DDL and grants, not data: a late data migration that depends on rows a later one
  writes is not caught. The rule above still forbids it.

## Alternatives considered
- **Rename the late migration to a newer timestamp:** edits a merged migration, which dev and staging databases that
  already applied it would then refuse, and the next late merge brings the same failure.
- **One Flyway history per schema (a Flyway bean per plugin):** removes the ordering between plugins, but every
  plugin would need its own configuration, and nothing would order a plugin's migrations after the core ones it relies
  on. Revisit if the rule above proves hard to keep.
- **Leave it off and fix each case by hand at deploy:** production stays down until someone renames or repairs.
