# ADR 0021 — Progress streaming for the assistant, without token streaming

- **Status:** accepted
- **Date:** 2026-12-10
- **Refs:** technical report RF21, RNF05, RNF11–RNF14; ADR 0011, 0016, 0017, 0019, 0020; `docs/ai-assistant.md`,
  `docs/ai-assistant-study.md`

## Context
An answer takes several seconds (context, retrieval, the model, the checks) and the chat shows only three dots.
Chat products stream the model's tokens as they are produced. Here the core must validate a reply before any of it is
shown or stored: it must cite known legislation and only that, match its sources exactly, carry the AI-generated
label, and the held-for-review and handoff rules decide whether the person may read it at all (RNF05, RNF12, RNF14,
ADR 0016, 0019). A half-written reply cannot be checked, and text that is shown cannot be taken back.

## Decision
- **No unvalidated model text reaches the browser, or is stored.** The AI Service is not asked to stream and the
  AI Gateway stays a single request and response. Only the core's own progress is streamed.
- `POST /api/assistant/conversations/{id}/messages/stream` is the Server-Sent Events variant of
  `POST .../messages`: the same body, permission, tenant rules, audit, held-for-review and handoff behaviour, because
  it calls the same `Conversations.send` (which takes a progress callback; nothing is duplicated). It writes
  `event: status` (`retrieving`, `drafting`, `verifying`, no text), then exactly one `event: message` (the JSON of the
  plain endpoint) or `event: error` (its problem JSON, produced by the same exception handlers), then closes.
- The work stays on the request thread and the events are flushed to the servlet response as the stages pass. That
  keeps the tenant (`TenantContext`), the security context and the transaction semantics of the plain endpoint, which
  an `SseEmitter` or `StreamingResponseBody` on another executor would have to copy across threads.
- The plain endpoint stays, and so does the client's way to it: when the stream cannot be used before its first
  event, the shell sends the plain request. After the first event there is no retry (the question may be stored).
- The shell reads the stream with `fetch` (an `EventSource` cannot POST), with the cookie, CSRF token and tenant
  header of `host.api`, and shows a short status line in Portuguese under the pending question.

## Consequences
- (+) The wait is explained and the guarantees do not change: whatever is shown was validated and stored first.
- (+) One code path for both endpoints, so a rule changed in `Conversations.send` applies to both.
- (-) The reply still appears all at once, after the model has finished. Perceived speed improves, latency does not.
- (-) The stages are the core's steps, not the AI Service's: retrieval runs inside the single AI call, so `retrieving`
  and `drafting` are written close together. Finer stages need the AI Service to report them (a contract change).
- (-) A request thread is held for the whole exchange, as the plain endpoint already does. A reverse proxy must not
  buffer or time out the stream (`X-Accel-Buffering: no` is sent).
- (-) After the stream has started the HTTP status is 200 whatever happens; the failure is the `error` event.

## Alternatives rejected
- **Streaming model tokens.** Breaks validate-before-show (RNF05, RNF14) and the held-for-review rule.
- **Streaming tokens and retracting.** Text the person read cannot be unread, and prompt-injected text would be seen.
- **Polling a job.** More endpoints and state for the same few seconds.
- **`SseEmitter` on an executor.** Needs the tenant, security and transaction context copied across threads.
