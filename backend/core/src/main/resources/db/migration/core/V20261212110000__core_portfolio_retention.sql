-- ADR 0029: the portfolio assistant's retention.
--
-- 1. A stored answer keeps the label each of its sources had (it names the client), parallel to `sources`. An empty array
--    is a row from before this column: the page falls back to the tool's own label.
-- 2. core.portfolio_audit_event gets the policy of audit.audit_event (ADR 0013, RNF15): the actor (the Keycloak sub) is
--    replaced with a pseudonym after a year, the entry itself stays. The table is still INSERT-only for the application:
--    it calls core.anonymise_portfolio_actors(), a SECURITY DEFINER function owned by alinha_audit_admin, the same role
--    as audit.anonymise_actors(), which may change `actor` only.

alter table core.portfolio_message add column source_labels text[] not null default '{}';

do $$
begin
    if not exists (select from pg_roles where rolname = 'alinha_audit_admin') then
        create role alinha_audit_admin nologin;
    end if;
end
$$;

grant usage on schema core to alinha_audit_admin;
grant select on core.portfolio_audit_event to alinha_audit_admin;
grant update (actor) on core.portfolio_audit_event to alinha_audit_admin;

-- UPDATE and DELETE shared one trigger; UPDATE now has its own guard, DELETE is unchanged.
drop trigger portfolio_audit_event_insert_only on core.portfolio_audit_event;

create trigger portfolio_audit_event_no_delete
    before delete on core.portfolio_audit_event
    for each row execute function core.portfolio_audit_event_insert_only();

-- Everyone's UPDATE is refused, except alinha_audit_admin's, and then only when nothing but `actor` changes, and
-- `actor` only to a pseudonym.
create function core.portfolio_audit_event_guard_update() returns trigger
    language plpgsql as $$
begin
    if current_user = 'alinha_audit_admin'
       and (new.id, new.action, new.entity_id, new.details, new.occurred_at)
           is not distinct from
           (old.id, old.action, old.entity_id, old.details, old.occurred_at)
       and (new.actor is not distinct from old.actor or new.actor ~ '^anon-[0-9a-f]{32}$')
    then
        return new;
    end if;
    raise exception 'core.portfolio_audit_event is insert-only: % refused', tg_op
        using errcode = 'insufficient_privilege';
end
$$;

create trigger portfolio_audit_event_guard_update
    before update on core.portfolio_audit_event
    for each row execute function core.portfolio_audit_event_guard_update();

-- Replaces `actor` with a stable pseudonym on entries older than [older_than], at most [batch_size] at a time: the same
-- pepper and the same SHA-256 as audit.anonymise_actors, so one person has one pseudonym in both trails. `system` is not
-- a person and stays.
create function core.anonymise_portfolio_actors(older_than timestamptz, pepper text, batch_size int default 1000)
    returns int
    language plpgsql
    security definer
    set search_path = pg_catalog, core
as $$
declare
    changed int;
begin
    if pepper is null or length(pepper) < 16 then
        raise exception 'anonymise_portfolio_actors needs a pepper of at least 16 characters';
    end if;
    if older_than is null or older_than > now() - interval '1 year' then
        raise exception 'anonymise_portfolio_actors only touches entries older than one year';
    end if;
    with todo as (
        select id from core.portfolio_audit_event
        where occurred_at < older_than and actor <> 'system' and actor !~ '^anon-[0-9a-f]{32}$'
        order by occurred_at
        limit greatest(batch_size, 1)
        for update skip locked
    )
    update core.portfolio_audit_event e
    set actor = 'anon-' || left(encode(sha256(convert_to(pepper || ':' || e.actor, 'UTF8')), 'hex'), 32)
    from todo
    where e.id = todo.id;
    get diagnostics changed = row_count;
    return changed;
end
$$;

-- Owned by the role that may update `actor`, so the trigger sees it (the same steps as V20261206170200: CREATE on the
-- schema and a membership with SET and INHERIT, both for this statement only).
grant create on schema core to alinha_audit_admin;
do $$
declare
    temporary boolean := not (pg_has_role(current_user, 'alinha_audit_admin', 'set')
                              and pg_has_role(current_user, 'alinha_audit_admin', 'usage'));
begin
    if temporary then
        execute format('grant alinha_audit_admin to %I with inherit true, set true granted by %I', current_user, current_user);
    end if;
    alter function core.anonymise_portfolio_actors(timestamptz, text, int) owner to alinha_audit_admin;
    revoke all on function core.anonymise_portfolio_actors(timestamptz, text, int) from public;
    grant execute on function core.anonymise_portfolio_actors(timestamptz, text, int) to alinha_app;
    if temporary then
        execute format('revoke alinha_audit_admin from %I granted by %I', current_user, current_user);
    end if;
end
$$;
revoke create on schema core from alinha_audit_admin;
