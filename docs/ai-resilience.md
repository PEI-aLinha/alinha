# AI resilience: the LLM never blocks a task (#35)

The AI only drafts. Every page that uses it already has a deterministic result (the Compliance Engine's status and
order), so when the AI Service is slow or down the page shows that result and carries on.

## Three layers

| Layer | Where | What it does |
|---|---|---|
| Timeout and circuit breaker | `core.aigateway.internal.HttpAiServiceClient`, `CircuitBreaker` | 2 s to connect, 125 s to answer (the AI Service's 120 s `LLM_TIMEOUT_SECONDS` plus a margin: change both together; a 28-action roadmap or explanation takes 50-100 s, measured for #312). After 3 consecutive outages (unreachable, timeout, 502, 503, 504), calls fail at once with `circuit_open` for 60 s, then one probe call is let through. A 4xx, a 429, a 500 or a `502 draft_truncated` is about one request and never opens the circuit, which all tenants share. |
| Background retry | `AiGateway.requestDraft`, `AiRequestRetrier`, table `core.ai_request` | A draft that can come later is queued and sent by the core, with backoff, while the user carries on. |
| UI message | `AiUnavailableNotice` (`@alinha/ui`), `isAiUnavailable` (`@alinha/plugin-sdk`) | The page says that AI suggestions are missing or still coming, in plain Portuguese, next to the deterministic result. |

**Batches.** A roadmap or explanation over 25 actions is sent in parallel batches of at most 25 actions (at most 200
actions, so 8 batches), all at once, so the whole draft still fits one read timeout. The AI only ranks within a batch;
the batches follow the Compliance Engine's level order and the core offsets the ranks, so the AI never compares
actions of different batches: its ranking and rationales are valid within each batch only. One draft can therefore make up
to 8 calls at once: if all of them time out, that single draft can open the shared circuit. While the circuit is half
open only one batch gets the probe and the others fail with `circuit_open`, so the draft fails as a whole. A synchronous draft
(the assessment plugin's) then gets `unavailable` and the consultant asks again; only a queued draft is retried later
by the retrier. `AiTimeoutChainTest` keeps the chain LLM timeout (120 s) < core read timeout (125 s) < Nginx
(135 s) in order.

Settings live under `alinha.ai-service.*` (`AiServiceProperties`): `connect-timeout`, `read-timeout`, `failure-threshold`,
`open-for`, and `retry.*` (`enabled`, `poll-interval-ms`, `batch-size`, `max-attempts`, `backoff-base`,
`backoff-max`, `lease`, `circuit-open-deadline`).

## In a request: `draft()`

Call `AiGateway.draft()` outside a transaction. When it throws `AiServiceUnavailableException`, either catch it and
show the deterministic result with `<AiUnavailableNotice />`, or let it escape and `AiProblems` answers with a
Portuguese `detail`. The AI Service's own status and error code never reach the browser.

| Cause | Answer |
|---|---|
| Unreachable, timeout, 5xx, 429, open circuit | `503 AI_UNAVAILABLE` with `Retry-After` |
| No AI Service in this deployment (`not_configured`) | `503 AI_UNAVAILABLE`, no `Retry-After`: retrying will not help |
| Another 4xx, or an answer that is not a draft | `502 AI_SERVICE_ERROR`, logged as an error: a retry would repeat it |
| A draft that fails the checks | `502 AI_DRAFT_REJECTED` |

```tsx
const suggestions = useApiQuery(...)
if (isAiUnavailable(suggestions.error)) return <AiUnavailableNotice onRetry={() => suggestions.refetch()} />
```

## In the background: `requestDraft()`

```kotlin
transactions.executeWithoutResult {
    val assessment = assessments.save(...)
    aiGateway.requestDraft(request, requestedBy = "assessment", entityType = "assessment", entityId = assessment.id.toString())
}
```

- MANDATORY transaction: the request is queued only if the caller's write commits. Audited as `ai.draft.requested`.
- The context is built, checked and **redacted when queued** (RNF13): `core.ai_request.body` only ever holds the
  redacted request, and it is set to null when the request ends.
- One open request per (tenant, plugin, entity type, entity id, task): asking again returns the same id. With the
  same context nothing is written. A different context replaces the stored one (audited again as
  `ai.draft.requested`); if the request was `running`, it goes back to `pending` and that run's answer is discarded,
  so the draft announced is for the newest context. A request that had already ended is not touched: a new one is
  queued.
- The retrier claims one due request at a time in a short transaction, calls the AI Service with no transaction
  open, then stores the outcome as the request's tenant in a second transaction, together with its audit entry and
  event (RNF04). It runs on its own thread, so a long call never delays the jobs relay.

| AI Service answer | Result |
|---|---|
| A draft that passes the checks | `completed`; `ai.draft.created` with provenance (RNF14); `AiDraftReady` |
| A draft that fails the checks | `failed` / `REJECTED` at once (it would fail again); `AiDraftFailed` |
| Unreachable, 5xx, timeout | back to `pending` after `backoff-base` × 2ⁿ (≤ `backoff-max`); `failed` / `UNAVAILABLE` after `max-attempts` |
| Circuit open | back to `pending` after `open-for`, **not** counted as a failure; `failed` / `UNAVAILABLE` once `circuit-open-deadline` (1 h) has passed since it was queued |
| No token (`not_configured`) | `failed` / `NOT_CONFIGURED` at once |

A request whose run was lost (its instance died while sending, or storing the outcome failed) is claimed again once
its `lease` ends, and that counts as a failure; the old run can no longer finish it. At `max-attempts` it fails as
`UNAVAILABLE` (`last_error = lease_expired`) without another call to the AI Service.

### Operations

- **`retry.enabled=false`** stops the retrier only. `requestDraft` keeps queueing: new requests stay `pending`, with
  no event, until it is enabled again (on one instance at least), and then they are sent in order. Use it to stop
  calls to the AI Service during an incident, not to switch AI off; for that, unset the token (`not_configured`), and
  every queued request then fails at once with `AiDraftFailed` / `NOT_CONFIGURED`.
- **Retention:** a completed request keeps its checked `draft` (jsonb) in `core.ai_request`; the redacted `body` is
  deleted when the request ends. The draft is AI text derived from client data (RNF15), and it is kept until a
  follow-up adds a cleanup job and its retention period (#336); nothing deletes it today.

### Listening

```kotlin
@ApplicationModuleListener
fun on(event: AiDraftReady) {
    if (event.requestedBy != "assessment") return
    tenants.runAs(event) {
        val draft = aiDrafts.find(event.requestId, requestedBy = "assessment")?.draft ?: return@runAs
        transactions.executeWithoutResult {
            roadmaps.attachDraft(event.entityId, draft)
            aiGateway.recordProvenance(draft, event.task, "roadmap", event.entityId) // accepted: the gateway checked it
        }
    }
}
```

On `AiDraftFailed`, keep the deterministic result; while no event has arrived, show
`<AiUnavailableNotice state="pending" />`. Nothing AI-generated reaches the client before a consultant approves it
(RNF12).
