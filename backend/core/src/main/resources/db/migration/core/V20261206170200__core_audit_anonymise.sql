-- RNF15 (alinha#74): personal data in the audit trail is anonymised after one year, without breaking RNF04.
--
-- Only `actor` (the Keycloak sub) is personal data. `details` holds ids and field names, never a person (docs/audit.md),
-- so it stays untouched. The application still cannot UPDATE the table. It calls audit.anonymise_actors(), a SECURITY
-- DEFINER function owned by alinha_audit_admin, which refuses entries younger than a year. alinha_audit_admin cannot
-- log in, can update the column `actor` only, and the trigger below checks that no other column changed.

do $$
begin
    if not exists (select from pg_roles where rolname = 'alinha_audit_admin') then
        create role alinha_audit_admin nologin;
    end if;
end
$$;

grant usage on schema audit to alinha_audit_admin;
grant select on audit.audit_event to alinha_audit_admin;
grant update (actor) on audit.audit_event to alinha_audit_admin;

-- UPDATE and DELETE shared one trigger; UPDATE now has its own guard, DELETE and TRUNCATE are unchanged.
drop trigger audit_event_no_update_delete on audit.audit_event;

create trigger audit_event_no_delete
    before delete on audit.audit_event
    for each row execute function audit.reject_change();

-- Everyone's UPDATE is refused, except alinha_audit_admin's, and then only when nothing but `actor` changes, and
-- `actor` only to a pseudonym (ADR 0013).
create function audit.guard_update() returns trigger
    language plpgsql as $$
begin
    if current_user = 'alinha_audit_admin'
       and (new.id, new.tenant_id, new.action, new.entity_type, new.entity_id, new.details, new.occurred_at,
            new.ai_model, new.ai_prompt_version, new.ai_sources, new.ai_generated_at)
           is not distinct from
           (old.id, old.tenant_id, old.action, old.entity_type, old.entity_id, old.details, old.occurred_at,
            old.ai_model, old.ai_prompt_version, old.ai_sources, old.ai_generated_at)
       and (new.actor is not distinct from old.actor or new.actor ~ '^anon-[0-9a-f]{32}$')
    then
        return new;
    end if;
    raise exception 'audit.audit_event is append-only (RNF04): % refused', tg_op
        using errcode = 'insufficient_privilege';
end
$$;

create trigger audit_event_guard_update
    before update on audit.audit_event
    for each row execute function audit.guard_update();

-- Replaces `actor` with a stable pseudonym on entries older than [older_than], at most [batch_size] at a time.
-- The pseudonym is a SHA-256 of the pepper and the actor: the same person always gets the same one, but without the
-- pepper (kept outside the database) it cannot be turned back into a sub. `system` is not a person and stays.
create function audit.anonymise_actors(older_than timestamptz, pepper text, batch_size int default 1000)
    returns int
    language plpgsql
    security definer
    set search_path = pg_catalog, audit
as $$
declare
    changed int;
begin
    if pepper is null or length(pepper) < 16 then
        raise exception 'anonymise_actors needs a pepper of at least 16 characters';
    end if;
    -- The application can call this with any argument: the minimum age is enforced here, where it cannot be skipped.
    if older_than is null or older_than > now() - interval '1 year' then
        raise exception 'anonymise_actors only touches entries older than one year';
    end if;
    with todo as (
        select id from audit.audit_event
        where occurred_at < older_than and actor <> 'system' and actor !~ '^anon-[0-9a-f]{32}$'
        order by occurred_at
        limit greatest(batch_size, 1)
        for update skip locked
    )
    update audit.audit_event e
    set actor = 'anon-' || left(encode(sha256(convert_to(pepper || ':' || e.actor, 'UTF8')), 'hex'), 32)
    from todo
    where e.id = todo.id;
    get diagnostics changed = row_count;
    return changed;
end
$$;

-- Owned by the role that may update `actor`, so the trigger sees it. Changing the owner needs the migration user to act
-- as that role and the role to have CREATE on the schema. Both are given for this statement only: afterwards neither the
-- migration user can SET ROLE to it, nor can the role create anything. (A superuser is a member of every role anyway.)
grant create on schema audit to alinha_audit_admin;
do $$
declare
    -- Acting as the owner needs a membership with SET (to change an owner) and INHERIT (to replace its function). A
    -- superuser has both. A non-superuser that created the role (CREATEROLE) holds it with ADMIN only, by default, so it
    -- grants itself one more membership with both options, for this statement only. Revoking just that grant (GRANTED
    -- BY itself) leaves any membership it had before exactly as it was.
    temporary boolean := not (pg_has_role(current_user, 'alinha_audit_admin', 'set')
                              and pg_has_role(current_user, 'alinha_audit_admin', 'usage'));
begin
    if temporary then
        execute format('grant alinha_audit_admin to %I with inherit true, set true granted by %I', current_user, current_user);
    end if;
    alter function audit.anonymise_actors(timestamptz, text, int) owner to alinha_audit_admin;
    -- The grants on the function come before the revoke: only its owner (or a member of it) may change them.
    revoke all on function audit.anonymise_actors(timestamptz, text, int) from public;
    grant execute on function audit.anonymise_actors(timestamptz, text, int) to alinha_app;
    if temporary then
        execute format('revoke alinha_audit_admin from %I granted by %I', current_user, current_user);
    end if;
end
$$;
revoke create on schema audit from alinha_audit_admin;
