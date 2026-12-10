-- The AI assistant's conversations (#350, ADR 0016), owned by the core's AI Gateway module.
-- Conversations hold free text a person typed: personal data, deleted on request and after 180 days without activity.

create table core.assistant_conversation (
    id               uuid        primary key,
    tenant_id        uuid        not null,
    -- The token `sub` of the person who started it; no name or e-mail is stored.
    owner_sub        text        not null check (char_length(owner_sub) <= 255),
    kind             text        not null check (kind in ('question', 'policy_draft')),
    topic            text        check (char_length(topic) <= 40),
    status           text        not null check (status in ('open', 'awaiting_review', 'reviewed')),
    created_at       timestamptz not null,
    updated_at       timestamptz not null,
    last_activity_at timestamptz not null,
    -- When a consultant last approved it. Once reviewed, consultants see only the shared messages (assistant_message).
    reviewed_at      timestamptz
);

create index assistant_conversation_tenant_idx on core.assistant_conversation (tenant_id);
create index assistant_conversation_owner_idx on core.assistant_conversation (tenant_id, owner_sub);
create index assistant_conversation_activity_idx on core.assistant_conversation (tenant_id, last_activity_at);

create table core.assistant_message (
    id              uuid        primary key,
    tenant_id       uuid        not null,
    conversation_id uuid        not null references core.assistant_conversation (id) on delete cascade,
    role            text        not null check (role in ('user', 'assistant', 'consultant')),
    -- The `sub` of who wrote it: the owner or the consultant; null for the assistant.
    author_sub      text        check (char_length(author_sub) <= 255),
    text            text        not null check (char_length(text) <= 20000),
    -- The AI's own text, kept when a consultant edited the reply before approving it.
    original_text   text        check (char_length(original_text) <= 20000),
    sources         text[]      not null default '{}',
    not_answered    boolean     not null default false,
    held_for_review boolean     not null default false,
    -- Seen by reviewers: an exchange held for review, or a message a reviewer saw when approving. After the first
    -- review consultants see only these, never the person's ordinary exchanges since then (ADR 0016). Never unset.
    shared          boolean     not null default false,
    created_at      timestamptz not null
);

create index assistant_message_tenant_idx on core.assistant_message (tenant_id);
create index assistant_message_conversation_idx on core.assistant_message (conversation_id, created_at);
