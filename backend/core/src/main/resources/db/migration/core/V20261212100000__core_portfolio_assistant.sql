-- The consultant's portfolio assistant (ADR 0028): a read-only chat across the consultant's client organizations.
-- It belongs to the person (token `sub`), not to a tenant, so it has its own tables and no tenant_id. Messages hold
-- free text a person typed: personal data, deleted on request.

create table core.portfolio_conversation (
    id               uuid        primary key,
    owner_sub        text        not null check (char_length(owner_sub) <= 255),
    topic            text        check (char_length(topic) <= 40),
    created_at       timestamptz not null,
    updated_at       timestamptz not null,
    last_activity_at timestamptz not null
);

create index portfolio_conversation_owner_idx on core.portfolio_conversation (owner_sub, updated_at desc);
create index portfolio_conversation_activity_idx on core.portfolio_conversation (last_activity_at);

create table core.portfolio_message (
    id              uuid        primary key,
    conversation_id uuid        not null references core.portfolio_conversation (id) on delete cascade,
    role            text        not null check (role in ('user', 'assistant')),
    text            text        not null check (char_length(text) <= 20000),
    -- What the answer cites: legislation references and `org:<id>` sections, ids only.
    sources         text[]      not null default '{}',
    not_answered    boolean     not null default false,
    created_at      timestamptz not null
);

create index portfolio_message_conversation_idx on core.portfolio_message (conversation_id, created_at);

-- Every write of the two tables above, by id and flags only, never text (RNF04, RNF14). The platform's audit trail is per
-- tenant (`audit.audit_event.tenant_id`) and a portfolio request has none, so these writes get an INSERT-only trail of their own.
create table core.portfolio_audit_event (
    id          uuid        primary key,
    actor       text        not null,
    action      text        not null,
    entity_id   text        not null,
    details     jsonb       not null default '{}',
    occurred_at timestamptz not null
);

create index portfolio_audit_event_actor_idx on core.portfolio_audit_event (actor, occurred_at desc);

create function core.portfolio_audit_event_insert_only() returns trigger language plpgsql as $$
begin
    raise exception 'core.portfolio_audit_event is insert-only';
end;
$$;

create trigger portfolio_audit_event_insert_only
    before update or delete on core.portfolio_audit_event
    for each row execute function core.portfolio_audit_event_insert_only();
