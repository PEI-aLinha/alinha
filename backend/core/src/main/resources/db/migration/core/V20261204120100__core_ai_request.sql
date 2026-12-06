-- AI drafts queued with AiGateway.requestDraft (#35): the core sends them to the AI Service in the background and
-- retries while it is unavailable, so a slow or down LLM never blocks a task. Only the gateway calls the AI Service
-- (RNF11): there is no worker here. Read across tenants by the retrier (core only, JdbcClient); requestDraft stamps
-- tenant_id from TenantContext.
create table core.ai_request (
    id              uuid        primary key,
    tenant_id       uuid        not null,
    task            text        not null,                 -- AiTask wire name, e.g. roadmap
    requested_by    text        not null,                 -- plugin id that queued it
    entity_type     text        not null,
    entity_id       text        not null,
    body            jsonb,                                -- the REDACTED AI Service request (RNF13); null once finished
    status          text        not null default 'pending'
                    check (status in ('pending', 'running', 'completed', 'failed')),
    failures        int         not null default 0 check (failures >= 0),
    max_attempts    int         not null check (max_attempts >= 1),
    next_attempt_at timestamptz not null default now(),  -- for a running request: when its lease ends
    claim           uuid,                                 -- the current run; a run whose lease ended cannot finish
    last_error      text,                                 -- a short code, never the body or the draft
    draft           jsonb,                                -- the checked draft, once completed
    failure         text check (failure in ('REJECTED', 'UNAVAILABLE', 'NOT_CONFIGURED')),
    created_at      timestamptz not null default now(),
    finished_at     timestamptz,
    check ((status = 'completed') = (draft is not null)),
    check ((status = 'failed') = (failure is not null)),
    check ((status in ('completed', 'failed')) = (body is null))
);

-- Retrier: due pending requests, and running ones whose lease ended (their instance died).
create index ai_request_due_idx on core.ai_request (next_attempt_at) where status in ('pending', 'running');

-- One open request per plugin, entity and task in a tenant: asking again returns it.
create unique index ai_request_open_uq on core.ai_request (tenant_id, requested_by, entity_type, entity_id, task)
    where status in ('pending', 'running');

grant usage on schema core to alinha_app;
revoke all on core.ai_request from public, alinha_app;
grant select, insert, update on core.ai_request to alinha_app;
