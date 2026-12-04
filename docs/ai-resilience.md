# AI resilience: the LLM never blocks a task (#35)

The AI only drafts. Every page that uses it already has a deterministic result (the Compliance Engine's status and
order), so when the AI Service is slow or down the page shows that result and carries on.

## Three layers

| Layer | Where | What it does |
|---|---|---|
| Timeout and circuit breaker | `core.aigateway.internal.HttpAiServiceClient`, `CircuitBreaker` | 2 s to connect, 30 s to answer. After 3 failures (unreachable, 5xx) since the last success, calls fail at once with `circuit_open` for 60 s, then one probe call is let through. |
| Background retry | `AiGateway.requestDraft`, `AiRequestRetrier`, table `core.ai_request` | A draft that can come later is queued and sent by the core, with backoff, while the user carries on. |
| UI message | `AiUnavailableNotice` (`@alinha/ui`), `isAiUnavailable` (`@alinha/plugin-sdk`) | The page says that AI suggestions are missing or still coming, in plain Portuguese, next to the deterministic result. |

Settings live under `alinha.ai.*` (`AiServiceProperties`): `connect-timeout`, `read-timeout`, `failure-threshold`,
`open-for`, and `retry.*` (`enabled`, `poll-interval-ms`, `batch-size`, `max-attempts`, `backoff-base`,
`backoff-max`, `lease`).

## In a request: `draft()`

Call `AiGateway.draft()` outside a transaction. When it throws `AiServiceUnavailableException`, either catch it and
show the deterministic result with `<AiUnavailableNotice />`, or let it escape: `AiProblems` answers
`503` with `code: AI_UNAVAILABLE`, a Portuguese `detail` and `Retry-After`. A draft that fails the checks is
`502 AI_DRAFT_REJECTED`. The AI Service's own status and error code never reach the browser.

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
- One open request per (tenant, plugin, entity type, entity id, task): asking again returns the same id.
- The retrier claims one due request at a time in a short transaction, calls the AI Service with no transaction
  open, then stores the outcome as the request's tenant in a second transaction, together with its audit entry and
  event (RNF04). It runs on its own thread, so a long call never delays the jobs relay.

| AI Service answer | Result |
|---|---|
| A draft that passes the checks | `completed`; `ai.draft.created` with provenance (RNF14); `AiDraftReady` |
| A draft that fails the checks | `failed` / `REJECTED` at once (it would fail again); `AiDraftFailed` |
| Unreachable, 5xx, timeout | back to `pending` after `backoff-base` × 2ⁿ (≤ `backoff-max`); `failed` / `UNAVAILABLE` after `max-attempts` |
| Circuit open | back to `pending` after `open-for`, **not** counted as a failure |
| No token (`not_configured`) | `failed` / `NOT_CONFIGURED` at once |

A request whose instance died while sending is claimed again once its `lease` ends; the old run can no longer finish
it.

### Listening

```kotlin
@ApplicationModuleListener
fun on(event: AiDraftReady) {
    if (event.requestedBy != "assessment") return
    tenants.runAs(event) {
        val draft = aiDrafts.find(event.requestId)?.draft ?: return@runAs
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
