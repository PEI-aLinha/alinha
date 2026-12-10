# ADR 0020 — Feedback, openable sources, a consultant inbox, guided policy drafts and progress streaming

- **Status:** accepted
- **Date:** 2026-12-10
- **Supersedes:** the "policy drafts are refused" part of ADR 0016 (`POLICY_DRAFT_NOT_AVAILABLE`)
- **Refs:** technical report RF21, RF23, US18, RNF03, RNF04, RNF11–RNF14; ADR 0010, 0016, 0018, 0019;
  `docs/ai-assistant.md`

## Context
The chat answers, proposes operations and hands over to a consultant, but nobody can tell how well it does, a citation
is a label with no text behind it, the consultant has to open every client to find the conversations waiting for them,
and RF23 (a policy drafted from the person's answers) was reserved and refused.

## Decision
- **Feedback.** The owner rates an assistant reply `up` or `down` (a reason only with `down`: `wrong`, `incomplete`,
  `not_useful`, `unclear`, `other`), replacing any earlier rating. Stored as columns of `assistant_message` (additive
  migration), served to the owner only, audited with ids and the rating in the same transaction, never the text. The
  consultant reads **counts** per organization (`conversation:review`): no text, no person. A held reply cannot be
  rated: the owner cannot read it.
- **Sources.** `GET /api/assistant/sources?reference=` shows the text of a legislation excerpt. The reference must be
  one the knowledge index lists (`KnownSources`), so it is a lookup of what an answer cited and never a search; the
  call reaches the AI Service (`GET /v1/excerpts`) only through the AI Gateway (RNF11). Public legislation only, no
  tenant data in or out.
- **Inbox.** `GET /api/assistant/handoffs` is tenant-agnostic (ADR 0010): the organizations are those of the token's
  `tenants` claim, read one by one with `AssignedTenantReads`, so the tenant filter and read-only transactions of the
  portfolio endpoints apply. Items hold ids, the reason, the time and the organization's name (from the organization
  plugin's assistant context provider, as the core has no names): never text.
- **Policy drafts.** `contracts/assistant/policies.v1.yaml` is the catalogue (data, RNF18). The person answers a few
  plain questions (500 characters each, validated against the catalogue); the AI Service task `policy` writes the
  document from them. The catalogue entry is trusted context, the answers are untrusted data and are redacted (RNF13).
  The output goes through the same checks as any free-text draft (it must cite known legislation, and only that).
  **The reply is always held for a consultant** (RNF12, ADR 0016): the owner is told it waits, never reads it before
  another consultant approves it, and nothing is stored when the AI fails. A consultant's own draft is not held, as for
  any of their conversations.
- **Card labels.** The core builds what an action card lists (`details`, `personalFields`) from the catalogue's
  `label` and `valueLabels`, never from AI text.

- **Progress, not tokens.** `POST .../messages/stream` is the Server-Sent Events variant of sending a message: it
  calls the same `Conversations.send` and writes `status` events (`retrieving`, `drafting`, `verifying`, no text), then
  one `message` (the plain endpoint's JSON) or `error`. No model token is ever streamed: the core validates a reply
  (known sources, AI label, held-for-review, handoff; RNF05, RNF12, RNF14) before any of it is shown or stored, and
  shown text cannot be taken back. It runs on the request thread so tenant, security and transactions are those of the
  plain endpoint, which stays; the shell uses `fetch` (an `EventSource` cannot POST) and falls back to the plain
  request if the stream fails before its first event, and never retries after it. Rejected: streaming tokens (breaks
  validate-before-show), streaming and retracting, polling a job, an `SseEmitter` on another executor (context would
  have to be copied across threads).

## Consequences
- (+) The team sees where the assistant fails, citations can be read, the inbox needs no client-by-client search and a
  policy draft has a guided path with the same human gate as every other AI document.
- (+) No plugin changes: the inbox reads the existing `organization` context provider for the name, with a fallback.
- (−) A reviewer cannot rate a conversation they do not own, by design: feedback is the person's own.
- (−) A stored card from before this change has no `details`; its `summary` still says what it does.
- (−) The reply still appears all at once: perceived speed improves, latency does not. The stages are the core's steps
  (retrieval runs inside the single AI call, so `retrieving` and `drafting` are written close together).
- (−) A request thread is held for the whole exchange, as the plain endpoint already does; a reverse proxy must not
  buffer the stream (`X-Accel-Buffering: no` is sent), and after it starts the HTTP status is 200 whatever happens.
