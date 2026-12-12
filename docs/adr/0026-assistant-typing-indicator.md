# ADR 0026 — "Is writing..." in the assistant chat is ephemeral

- **Status:** accepted
- **Date:** 2026-12-12
- **Refs:** ADR 0016, 0018, 0020, 0025; RNF03, RNF07

## Context
The client, the consulting team and the assistant share one conversation (ADR 0025). Nobody could tell whether the
other side was answering, so people wrote twice or waited without knowing. The indicator is a convenience, not a record.

## Decision
- **Redis only, with an expiry.** `POST /api/assistant/conversations/{id}/typing` sets `typing:{tenant}:{conversation}:{role}`
  for about 6 seconds; `GET` on the same path returns the roles typing, leaving out the caller's own. The role is
  `client` or `consultant` (a caller with `conversation:review`), never an id or a name. The server sets `ai` for the
  length of a turn (`messages/stream` and `continue/stream`) and removes it in a `finally`; a 150 s expiry only bounds a crash.
- **No audit, no PostgreSQL.** It is not a write of platform data. The tenant comes from the token (RNF03), permission is
  `conversation:write` (the consultant has it too), and a conversation the caller cannot see is a `404`, like the
  conversation itself.
- **Redis down is silent.** A failed or missing Redis means nobody is shown as typing and the call still answers (`204` or an
  empty list). Typing never fails a request or a message.
- **Polling, not SSE or WebSocket.** The client pings at most every 3 seconds while a person types and reads every 2 seconds,
  only with the conversation open and the tab visible. A persistent channel would add a second long-lived connection per
  open chat for a signal that tolerates a two-second delay.
- **Outside the AI rate buckets.** The two paths are not in `RedisRateLimitFilter.ASSISTANT_PATHS` (the shared 120/min and
  per-conversation AI buckets): typing is not a model turn. They still count against the ordinary per-user bucket.
  Nginx and the BFF route them like any `/api` call, and the 135 s stream timeout is untouched.

## Consequences
- A person typing is visible only to the others in that conversation, for a few seconds, and leaves no trace.
- Polling adds about one light request per two seconds per open conversation; a Redis `MGET` of three keys.
