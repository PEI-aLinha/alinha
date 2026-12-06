-- RNF15 (alinha#74): two core entries name a person outside `actor`, so anonymising `actor` alone left their sub behind.
--   - tenant.member-removed: the removed analyst's sub is the `entity_id` (`entity_type` = 'member').
--   - tenant.consultant_assigned: the consultant's sub is `details.consultant`.
-- audit.anonymise_actors now gives those the same pseudonym as `actor`, so "the consultant assigned here" and "the
-- consultant who did this" stay the same pseudonym. The guard trigger lets alinha_audit_admin change exactly those
-- two places besides `actor`, each only to a pseudonym; every other column stays as it was.

grant update (entity_id, details) on audit.audit_event to alinha_audit_admin;

create or replace function audit.guard_update() returns trigger
    language plpgsql as $$
begin
    if current_user = 'alinha_audit_admin'
       and (new.id, new.tenant_id, new.action, new.entity_type, new.occurred_at,
            new.ai_model, new.ai_prompt_version, new.ai_sources, new.ai_generated_at)
           is not distinct from
           (old.id, old.tenant_id, old.action, old.entity_type, old.occurred_at,
            old.ai_model, old.ai_prompt_version, old.ai_sources, old.ai_generated_at)
       -- `actor` may only become a pseudonym (ADR 0013).
       and (new.actor is not distinct from old.actor or new.actor ~ '^anon-[0-9a-f]{32}$')
       -- The subject of a 'member' entry may become a pseudonym; any other entity_id stays.
       and (new.entity_id is not distinct from old.entity_id
            or (old.entity_type = 'member' and new.entity_id ~ '^anon-[0-9a-f]{32}$'))
       -- In details, only the key `consultant` may change, and only to a pseudonym.
       and (new.details is not distinct from old.details
            or (new.details - 'consultant' is not distinct from old.details - 'consultant'
                and new.details ->> 'consultant' ~ '^anon-[0-9a-f]{32}$'))
    then
        return new;
    end if;
    raise exception 'audit.audit_event is append-only (RNF04): % refused', tg_op
        using errcode = 'insufficient_privilege';
end
$$;

-- Same signature, owner and grants as before (CREATE OR REPLACE keeps them). Replacing it needs the migration user to
-- act as the owner and the owner to have CREATE on the schema: both only for this statement, as in V20261206170200.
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
    execute $fn$
create or replace function audit.anonymise_actors(older_than timestamptz, pepper text, batch_size int default 1000)
    returns int
    language plpgsql
    security definer
    set search_path = pg_catalog, audit
as $body$
declare
    pseudonym constant text := '^anon-[0-9a-f]{32}$';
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
        where occurred_at < older_than
          and ((actor <> 'system' and actor !~ pseudonym)
               or (entity_type = 'member' and entity_id <> 'system' and entity_id !~ pseudonym)
               or (jsonb_typeof(details -> 'consultant') = 'string'
                   and details ->> 'consultant' <> 'system' and details ->> 'consultant' !~ pseudonym))
        order by occurred_at
        limit greatest(batch_size, 1)
        for update skip locked
    )
    update audit.audit_event e
    set actor = case when e.actor <> 'system' and e.actor !~ pseudonym
                     then 'anon-' || left(encode(sha256(convert_to(pepper || ':' || e.actor, 'UTF8')), 'hex'), 32)
                     else e.actor end,
        entity_id = case when e.entity_type = 'member' and e.entity_id <> 'system' and e.entity_id !~ pseudonym
                         then 'anon-' || left(encode(sha256(convert_to(pepper || ':' || e.entity_id, 'UTF8')), 'hex'), 32)
                         else e.entity_id end,
        details = case when jsonb_typeof(e.details -> 'consultant') = 'string'
                            and e.details ->> 'consultant' <> 'system' and e.details ->> 'consultant' !~ pseudonym
                       then jsonb_set(e.details, '{consultant}', to_jsonb('anon-' || left(encode(sha256(
                                convert_to(pepper || ':' || (e.details ->> 'consultant'), 'UTF8')), 'hex'), 32)))
                       else e.details end
    from todo
    where e.id = todo.id;
    get diagnostics changed = row_count;
    return changed;
end
$body$
$fn$;
    if temporary then
        execute format('revoke alinha_audit_admin from %I granted by %I', current_user, current_user);
    end if;
end
$$;
revoke create on schema audit from alinha_audit_admin;
