# ADR 0024 — The consultant's client briefing

- **Status:** accepted
- **Date:** 2026-12-11
- **Refs:** ADR 0010, 0013, 0016, 0017, 0018, 0019, 0023; technical report RNF03–RNF05, RNF07/08, RNF11–RNF14;
  `docs/ai-assistant.md`, `docs/rbac.md`, `contracts/openapi/alinha.yaml` (`getClientBriefing`, `suggestConversationReply`)

## Context
A consultant who opens a client (`/portfolio/:org/...`, tenant from `X-Alinha-Tenant`) needs the whole picture at a
glance, and the assistant should be grounded in it when the consultant asks. The prototype showed a static panel of
counts. The facts are spread over plugins, each with its own permissions and release rules (a consultant reads results
and draft risks the client may not see yet), and the core must not depend on a plugin.

## Decision
- **A plugin contributes a section** (`core.aigateway.AssistantBriefingProvider`, like the context providers and tools):
  `BriefingSection(id, title, status ok|attention|none, items[label, value, route?], nextActions)`. The provider reads its
  own data with its own repositories and the permissions its endpoints require, returns null when the caller lacks them or
  the tenant is not the request's, and never returns people, contacts, NIF or free text the client wrote. A `route` is a
  path relative to the client area, never a URL; the core drops any other.
- **The core assembles** (`BriefingService`): sections in `order`, then `id`; at most 12 items of at most 300 characters; a
  provider that throws is skipped and logged by type. Only for callers holding `conversation:review`; anyone else gets null.
  `ClientBriefing(organizationName, generatedAt, sections, nextActions)`.
- **Two sections are the core's own:** `conversations` (replies held for review and handed-off conversations of this
  tenant: count, age of the oldest in days, reasons; never a message, topic or owner) and `changes` (audit events of the
  last 7 days counted per area, at most 1000 read; never details or actors; needs `audit:read-all`).
- **Next actions are rules, not a model.** Each section proposes its own (`BriefingAction(label, reason, route, priority)`)
  from what it counted; the core orders them by priority, then by section, keeps six, and every one carries its reason.
  Examples: validate the assessment and roadmap when results are evaluated and the roadmap is not validated (10); review
  waiting conversations (20); review overdue roadmap actions (25); connect the code repository when absent (55).
- **Endpoint** `GET /api/assistant/briefing`, `@RequiresPermission("conversation","review")`, tenant from the token and
  header only. Read-only, no audit write.
- **The assistant.** `BriefingContextProvider` (id `briefing`, label «Ficha do cliente») adds one organization context
  section for a reviewer: one fact per section («estado. item: valor; …») and the next steps, cut and redacted by the
  collector like every section (RNF13, same size caps). The read tool `get_client_briefing` (permission
  `conversation:review`) gives the same summary, or one section's items with `section`. All of it is untrusted data to the
  model; the model may cite `org:briefing` or `org:get-client-briefing`.
- **Suggested reply.** `POST /api/assistant/conversations/{id}/suggest-reply` (`conversation:review`): for a conversation
  the consultant may review or help with (handed off or awaiting review; never their own: `403`), it asks the AI for an
  answer to the client's last question with the exchanges before it and the organization's context, which includes the
  briefing. It reuses the question path (`AiGateway.ask`): no new AI Service endpoint, no contract change. The result
  `{text, aiGenerated: true, sources, organizationSources, generatedAt}` is a draft for the consultant to edit and send
  through `/reply` or `/review`: nothing is stored or sent here (AI drafts, humans decide). Audited as
  `assistant.reply-suggested` with the conversation id and the draft's provenance, never text.
  An answer the legislation does not cover or the checks refuse is `422 SUGGESTION_NOT_AVAILABLE`; an unreachable AI
  Service is `502 AI_UNAVAILABLE`; a conversation where the client asked nothing is `409`.

## Consequences
- (+) One deterministic dossier for the UI and for the assistant, each fact from its owner with its permissions.
- (+) A new plugin adds a section with one bean, no core change.
- (−) The briefing reads every plugin on each call (no cache); fine for one client at a time, not for the portfolio.
- (−) "Overdue" roadmap actions are those past their due date: an action has no state of its own yet.
- (−) A suggested reply costs one model call and only sees the briefing as a summary (one fact per section).
