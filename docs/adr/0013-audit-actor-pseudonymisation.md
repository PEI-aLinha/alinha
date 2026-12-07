# ADR 0013: the audit trail is append-only except for pseudonymising the actor after a year

- Status: accepted
- Date: 2026-12-05
- Refs: RNF04, RNF15, alinha#74

## Context

`audit.audit_event` is INSERT-only (RNF04). RNF15 requires personal data to be anonymised after one year, and the
`actor` column holds a person's Keycloak `sub`. Two core entries also name a person elsewhere: the removed analyst is the
`entity_id` of `tenant.member-removed` (`entity_type` = `member`), and the assigned consultant is `details.consultant`
of `tenant.consultant_assigned`.

## Decision

One exception to append-only: the `actor` of an entry older than a calendar year may be replaced, once, by a stable
pseudonym (`anon-` and 32 hex digits of `SHA-256(pepper:actor)`). The `entity_id` of a `member` entry and
`details.consultant` get the same pseudonym of the sub they hold. Nothing else changes, and `DELETE` and `TRUNCATE`
stay refused for every role.

- The application role keeps `SELECT, INSERT` only. It calls `audit.anonymise_actors()`, a `SECURITY DEFINER` function
  that enforces the one-year floor.
- The function belongs to `alinha_audit_admin`, a role without login that may update `actor`, `entity_id` and `details`
  only. A trigger refuses any change other than those three pseudonyms.
- The pepper is stored outside the database (OpenBao `secret/alinha/app`), but it reaches PostgreSQL as a bind
  parameter on each call, so it is not hidden from the database server or its logs (see Consequences).

## Consequences

- The history still shows that two old entries were the same person, but no longer who.
- The pepper is sent to PostgreSQL with each call, so database parameter logging must stay off, and a compromised
  application role could pseudonymise old entries with another pepper (docs/audit.md).
- Changing the pepper splits one person into two pseudonyms.
- A new column in `audit.audit_event` must be added to the guard trigger.

## Alternatives rejected

- Deleting entries after a year: loses the trail RNF04 exists for.
- Hashing in the application and passing the new values: the application could then write any actor.
