-- The owner's rating of an assistant reply (thumbs up or down, with an optional reason). Additive: nullable columns on
-- the message, replaced when the person rates again. Never the text of the reply; the consultant sees counts only.

alter table core.assistant_message
    add column feedback_rating text
        constraint assistant_message_feedback_rating_check check (feedback_rating in ('up', 'down')),
    add column feedback_reason text
        constraint assistant_message_feedback_reason_check
            check (feedback_reason in ('wrong', 'incomplete', 'not_useful', 'unclear', 'other')),
    add column feedback_at timestamptz,
    -- A reason only explains a thumbs down.
    add constraint assistant_message_feedback_reason_down_check
        check (feedback_reason is null or feedback_rating = 'down');
