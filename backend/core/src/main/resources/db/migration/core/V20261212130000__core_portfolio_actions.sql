-- The portfolio assistant may propose operations for a client (ADR 0030): the cards of an answer, as the per-client
-- assistant stores them (`core.assistant_message.actions`), each naming the client it is about. Never a personal value.
alter table core.portfolio_message add column actions jsonb not null default '[]';
