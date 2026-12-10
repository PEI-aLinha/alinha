-- The assistant's handoff to a consultant and its proposed actions (ADR 0018, ADR 0019). Additive: columns with
-- defaults, and the status and role checks widened (a previous value stays valid).

alter table core.assistant_conversation drop constraint assistant_conversation_status_check;
alter table core.assistant_conversation add constraint assistant_conversation_status_check
    check (status in ('open', 'awaiting_review', 'reviewed', 'handed_off'));

-- Why and when a consultant was called, kept after a hand back. `handoff_active`: the assistant is paused.
alter table core.assistant_conversation
    add column handoff_reason text
        constraint assistant_conversation_handoff_reason_check
            check (handoff_reason in ('requested', 'low_confidence', 'out_of_scope', 'sensitive_topic')),
    add column handoff_at timestamptz,
    add column handoff_active boolean not null default false;

-- `notice`: the platform's own line in the thread ("a consultant joined"), never AI or person text.
alter table core.assistant_message drop constraint assistant_message_role_check;
alter table core.assistant_message add constraint assistant_message_role_check
    check (role in ('user', 'assistant', 'consultant', 'notice'));

alter table core.assistant_message
    add column answer_kind text
        constraint assistant_message_answer_kind_check
            check (answer_kind in ('legal', 'organization', 'guidance', 'conversation')),
    add column handoff_suggested boolean not null default false,
    -- The operations proposed with this reply, as the core validated them, with their state (pending, executed...).
    add column actions jsonb not null default '[]'::jsonb;
