# Domain events

Plugins talk to each other asynchronously through domain events, and synchronously only through `api/`.
This page lists every event, who publishes it and who consumes it.

## How an event works

- An event is a Kotlin `data class` in the publishing plugin's `events` package that implements
  `pt.alinha.pluginapi.DomainEvent`: `tenantId`, `correlationId` and `occurredAt`. The one exception is an event
  that several plugins publish, such as `EvidenceCollected`: it is defined once in `plugin-api` (see below).
- Publish it with Spring's `ApplicationEventPublisher` **inside the transaction** that made the change.
  Transactional listeners (the recipe in `docs/tenancy.md`) run only after that transaction commits: published
  outside one, the event never reaches them.
- The Spring Modulith event publication registry stores every publication in `public.event_publication`
  (migration `V20261116090100`) and marks it complete when its listener finishes. A listener that fails leaves
  its publication **incomplete, and nothing retries it yet**: `republish-outstanding-events-on-restart` is off.
  Log the failure. **Listeners must be idempotent** anyway, so retries can be turned on later.
- Events are stored in plain text. Put **ids and status values only** in them (user ids included): no names,
  emails or other personal data, no secrets, no document content. A consumer that needs more reads it through
  the publisher's `api/`.
- An event's fields are a contract between plugins. Do not remove or rename a field; add a new event
  (`...V2`) and keep the old one until every consumer has moved.

## Correlation id

`correlationId` links the request that started some work to every event that follows from it, so the whole
chain can be traced in the logs (`[correlation-id]` in each log line).

- The core gives every HTTP request an id (`X-Correlation-Id`: kept if the caller sends a UUID, otherwise
  created, and always returned in the response).
- When you create an event, take the id from `CorrelationContext.current()` (`core.tenant`).
- In a listener, wrap the work in `tenantContext.runAs(event) { ... }`: it sets the event's tenant **and**
  its correlation id, so the events you publish there continue the same chain. See `docs/tenancy.md`, rule 4.
- A job without an event uses `runAs(tenantId) { ... }`, which gives the whole block one new id.
- `dispatch()` keeps the id of the request that called it (`core.job_outbox.correlation_id`). `JobCompleted` and
  `JobFailed` carry that id, whoever ends the job (a worker result, the watchdog, the dead-job notifier), so a request
  can be traced through its job to the result. A job stored before the column existed gets a new id. The id is not
  in the job envelope (`contracts/jobs/*.v1` is frozen, and workers do not need it): add it in a v2 if a worker must log it.
- It is for tracing only. Never use it for access decisions: a caller can choose it, so two requests may
  share an id on purpose.
- Not covered: async MVC dispatches (`DeferredResult`, SSE) and the `/error` page run after the request's scope,
  so their log lines have no id (the response header still has it).

```kotlin
data class RiskRegistered(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    val riskId: UUID,
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

// in a @Transactional service method
events.publishEvent(RiskRegistered(tenants.current(), correlation.current(), risk.id))
```

## Catalogue

Fields are proposed: the publishing plugin's issue settles them. Every domain event also has `tenantId`,
`correlationId` and `occurredAt`. Issues are in the plugin's own repository (e.g. organization #2 is
`PEI-aLinha/alinha-plugin-organization#2`).

| Event | Published by | Consumed by | Planned consumers | Fields | Issue |
|---|---|---|---|---|---|
| `OrganizationRegistered` | organization | organization (automatic consultant assignment) | | `organizationId` | organization #2, #5 |
| `ConsultantAssigned` | organization | notifications (e-mail and in-app notice to the consultant and the Designated Officer, notifications #3, #4), dashboard-reports (read models, dashboard-reports #2) | | `organizationId`, `consultantId` | organization #5, notifications #3 |
| `TaskAssigned` | organization | notifications (e-mail and in-app notice to the assignee only; also on a new due date, notifications #4; the deadline for its reminder, notifications #5) | | `taskId`, `type`, `reference`, `assigneeId`, `dueDate` | organization #7, notifications #3 |
| `TaskCompleted` | organization | notifications (a done task gets no deadline reminder, notifications #5) | | `taskId`, `type`, `reference`, `assigneeId` | organization #7 |
| `TaskCancelled` | organization | none yet | the plugin that owns the work (e.g. assessment takes the question back) | `taskId`, `type`, `reference`, `assigneeId` | organization #39 |
| `TaskReminderRequested` | organization | none yet | notifications (reminder e-mail; at most one a day per task) | `taskId`, `type`, `reference`, `assigneeId`, `dueDate` | organization #39 |
| `AssetRegistered` | risk-assets | none yet | | `assetId` | risk-assets #2 |
| `RiskRegistered` | risk-assets | dashboard-reports (read models, dashboard-reports #2) | | `riskId` | risk-assets #4, dashboard-reports #2 |
| `AssessmentSubmitted` | assessment | notifications (e-mail and in-app notice to the organization's consultants, notifications #4) | | `assessmentId` | assessment #5, notifications #4 |
| `AssessmentEvaluated` | assessment | dashboard-reports (read models, dashboard-reports #2) | | `assessmentId`, `framework`, `catalogueVersion`, `coverage`, `openGaps`, `engineVersion` (`coverage`, `openGaps` and `engineVersion` nullable, each on its own) | assessment #5, assessment #50 (the three figures), dashboard-reports #2 |
| `RoadmapValidated` | assessment (defined with the roadmap; published by the validation step, assessment #8; carries `hasNote`, never the note's text) | notifications (e-mail and in-app notice to the Designated Officer, notifications #4), dashboard-reports (read models: pending validations in the portfolio, dashboard-reports #31) | | `assessmentId`, `roadmapId`, `validatedBy` | assessment #8, notifications #4, dashboard-reports #31 |
| `EvidenceCollected` | code-repository, external-surface | dashboard-reports (read models and the traceability view's evidence, dashboard-reports #2), assessment (shows each question as technically verified or in conflict beside its answer, never sets an answer, assessment #10) | | `provider`, `evidenceId`, `controlIds`, `outcome`, `strength` | code-repository #1, external-surface #1, assessment #10 |
| `JobCompleted` / `JobFailed` | core (`core.jobs`) | code-repository, external-surface (each the plugin that dispatched the job: filter by `requestedBy`) | | `jobId`, `type`, `requestedBy`, `attempt` (+ `error` on `JobFailed`) | alinha #13 |
| `CatalogueVersionPublished` | core (`core.compliance`) | none yet | | `framework`, `version`, `title` | alinha #21 |
| `ConversationSubmittedForReview` | core (`core.aigateway`, the AI assistant) | notifications (in-app notice and e-mail to the organization's consultants, link `/portfolio/<org>?chat=<id>`; no conversation text) | | `conversationId`, `ownerSub` | alinha #350 |
| `ConversationReviewed` | core (`core.aigateway`, the AI assistant) | notifications (in-app notice and e-mail to the conversation's owner, link `/org/<org>?chat=<id>`) | | `conversationId`, `ownerSub` | alinha #350 |
| `ConversationHandedOff` | core (`core.aigateway`, the AI assistant) | notifications (in-app notice and e-mail to the organization's consultants, link `/portfolio/<org>?chat=<id>`; no conversation text) | | `conversationId`, `ownerSub`, `reason` (`requested`, `low_confidence` or `out_of_scope`; ADR 0025) | alinha, ADR 0018 |
| `ConversationHandedBack` | core (`core.aigateway`, the AI assistant) | none yet | | `conversationId`, `ownerSub` | alinha, ADR 0018 |
| `ConversationConsultantReplied` | core (`core.aigateway`, the AI assistant) | notifications (in-app notice and e-mail to the conversation's owner, link `/org/<org>?chat=<id>`; no text) | | `conversationId`, `ownerSub` | alinha, ADR 0018 |

The notification e-mails above are the notifications plugin's own and are separate from the chat's contact path: the person reaches the consultant in the chat (ADR 0025), never by e-mail.

**"Consumed by" is checked in CI** (`scripts/check-event-consumers.mjs`, alinha#217): each plugin named there lists the
event in its `plugin.yaml` `consumes` and has a listener for it in the code the main repo points at, and each event
a plugin consumes names that plugin there. A consumer that is not built yet, or not merged and pointed at yet, goes
in "Planned consumers" with its issue. So the pull request that moves a plugin's pointer to a commit with a new
listener also moves that consumer to "Consumed by" (as with `pnpm-lock.yaml`, push it to Dependabot's branch).

`EvidenceCollected` and `EvidenceStrength` are defined once in `plugin-api` (`pt.alinha.pluginapi`),
not in a provider's `events/` package: every provider publishes the same event, so a consumer depends on
`plugin-api` only and never on a provider plugin. One event per stored piece of evidence; the evidence itself stays
in the provider's schema until the Policy & Evidence plugin exists (post-MVP). `outcome` is
`SATISFIED` or `NOT_SATISFIED`: a failed check is evidence of a gap, never of compliance. Which check is evidence for
which control is set in the catalogue's evidence map (`frameworks/<framework>/evidence-vN.yaml`, alinha#29): a
provider takes `controlIds` from it with `CatalogueRegistry.evidenceMap` (code-repository still has its own copy,
`ControlMapping`, until it moves). Nothing checks `controlIds` against the map when the event is consumed.

`RoadmapValidated` is also the consultant's approval of the AI-drafted roadmap: nothing AI-generated reaches the
client before it (see `CLAUDE.md` > "AI drafts, humans decide").

### Global events

`CatalogueVersionPublished` is **not** a `DomainEvent`: a catalogue applies to every tenant, so it has no
`tenantId` or `correlationId`. It is published on every startup, once per loaded catalogue version, so its
consumers must be idempotent. Do not call `runAs` in its listeners.

## Declaring events in the plugin

Each plugin lists the names of the events it publishes and consumes in its `PluginManifest`
(`publishes`, `consumes`). Update the manifest in the same PR that adds the publisher or the listener, and keep
this page in sync: `node scripts/check-event-consumers.mjs` (also run by `pnpm test` and CI) says where it is not.
