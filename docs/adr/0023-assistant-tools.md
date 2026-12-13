# ADR 0023 — The assistant looks things up with read tools

- **Status:** accepted
- **Date:** 2026-12-11
- **Refs:** ADR 0016, 0017, 0019, 0020; technical report RF21, RNF03–RNF05, RNF07/08, RNF11–RNF14;
  `docs/ai-assistant.md`, `contracts/ai/ai-service.v1.yaml` (`/v1/agent/turns`)

## Context
Every question carries the same few facts about the organization (ADR 0017): counts and a top 10. «Que ativos de
criticidade alta não têm responsável?» needs data chosen by the question, and sending everything every time neither
fits nor respects "only what is needed". Language models can ask for it: they name a tool and its arguments, and
answer once they have the result.

## Decision
- **The loop is in the core; the AI Service stays stateless.** Each step is one `POST /v1/agent/turns` with the same
  context and tools and every earlier step; it answers with the calls to run or the final draft. The core runs the
  tools, so the permissions, the tenant filter and the audit are the platform's own, and the AI Service still reaches no
  platform data (RNF11). The model's text beside a call is echoed back and never shown or stored.
- **A tool is a plugin's bean** (`core.aigateway.AssistantTool`: spec and `call`), like the context providers, so the
  core depends on no plugin and `plugin-api` does not change. Rules:
  - read-only (it runs in a read-only transaction, 5 s) and only the current tenant's data (RNF03);
  - the same permission and release rules as the plugin's own endpoint; a tool the caller may not use is neither
    offered nor run;
  - facts, not judgements (RNF05), nothing unapproved the caller may not see (RNF12), and no people;
  - no `personal` params. Arguments are the model's, so untrusted: only declared params reach the tool, checked like
    an action's (ADR 0019), nothing coerced. A value that does not fit makes the call `invalid` rather than being
    dropped, because a filter silently left out answers another question.
- **Limits** (`alinha.assistant.agent`): off by default; 4 model calls per question, the last one made to answer;
  4 tool calls per step and 8 per question; 100 s for the whole turn (each model call gets what is left less 10 s, at
  most 120 s, and under 30 s left it must answer); 30 facts per result, 48 KiB of facts per turn, 256 KiB per request.
  An identical call in a turn is answered from the first one's result.
- **Results are never stored.** They live for the turn. The conversation keeps the answer and the ids it cites; the
  audit keeps `mode` (`agent`, `text`, `text-fallback`), the number of model calls and each tool as `name:status`,
  never arguments, results or text (RNF14).
- **Redaction and citations.** Facts go through the `Redactor` like the rest of the context (RNF13). Each result is a
  section `org:<tool-name>` (`-2`, `-3` for further ones) that the answer may cite; the final draft passes the same
  checks as any answer (ADR 0017, 0019), the hold for review (ADR 0016) included. A stored citation shows the tool's
  label.
- **Fallback.** With the flag off, no tool the caller may use, or an AI Service without the path (404) or a provider
  without tools (422 `tools_not_supported`, remembered for 5 minutes), the question is answered by one draft, as before.
  Any later failure is the AI being unavailable: nothing is stored.
- **Progress.** The streaming endpoint (ADR 0020) sends `status` with stage `consulting` and «A consultar: <tool>».
- **Invariant: assistant text renders no links or images.** A tool result is untrusted data that reaches the model;
  an answer that could render a link or load an image would let an injected instruction send data out.
- **Writing stays a proposal the person confirms** (ADR 0019). Tools only read; this ADR decides nothing else about
  operations that change data.

## Considered options
- **The loop in the AI Service, calling back into the core for each tool.** Needs the AI Service to hold the person's
  token or a credential that reads any tenant, an API into the core for it, and tenant and permission checks across a
  process boundary. Rejected.
- **More facts in the context instead.** Grows every request for every question, sends data the question does not need
  and still cannot filter. Rejected.
- **Free queries over the database, or tools generated from the OpenAPI.** No place to decide what a model may read.
  Rejected.

## Consequences
- (+) Answers about the company's own data, chosen by the question and cited.
- (−) A question can take several model calls and holds a request thread for up to the deadline.
- (−) More of the organization's data may reach the AI Service in one turn: bounded, redacted, per permission. A plugin
  adding a tool must follow the rules in its KDoc; a review should check its permission, tenant filter and that it
  returns no personal data.
- (−) The 5 s limit bounds database statements, not a tool that is slow elsewhere.
- (−) The model-call timeout shrinks with the turn's deadline. So that one organization's slow turns do not switch AI
  off for all, a `504 provider_timeout` on a call given less than 120 s does not count towards the shared circuit breaker
  (every other outage does). With the default 100 s deadline no tool-loop timeout counts, so a provider that is only slow
  is noticed by the drafts' calls, not by these.

## Amendment: editing descriptive attributes

«Muda o SRV01 para criticidade baixa» is an operation on a record that already exists. ADR 0019 keeps "setting a status
or level" off the assistant's list (RNF05). This amendment narrows that line, and only it:

- **A person's own description of a thing may be proposed.** An asset's criticality, type and description, and a critical
  service's criticality and description, are inputs the organization already types in its own forms. **Statuses,
  computed risk levels, approvals, domains and integrations stay off**, as do names, owners and the links between
  records. The person still confirms (ADR 0019), with the endpoint's permission (`asset:edit`, `critical-service:edit`).
- **The AI never decides which record.** An action param may declare the entity type it references
  (`AssistantParamSpec.entity`), and a tool names the records it showed (`AssistantToolResult.entities`: type, id,
  label). The core accepts the value only if it is the id or the unique exact label of a record of that type returned in
  **this turn**, replaces it with the id and drops the proposal otherwise. The card shows the label, from the core, and
  the person cannot type or change the record there. Entities are not sent to the AI Service as a field of their own
  and are not stored beyond what the card holds.
- **Without tools, not offered.** With the flag off, or on the one-draft fallback, these actions are left out of what the
  model is told it may propose.
- **Partial by construction.** The endpoints are `PATCH`es of those attributes alone: what is absent or blank stays. A
  proposal with nothing to change is dropped. No `version` travels, so the change applies to the record as it is when the
  person confirms, even if it changed since the card was made.

## Amendment: proposals are tools too

With tools the model proposes an operation by calling `propose_<action-id>` (hyphens as underscores) instead of writing
an `<action>` tag. A tag with a wrong param was dropped without the model learning why; a call gets an answer.

- **The core handles the call, no plugin code runs.** There is one `propose_*` tool per operation the caller may confirm
  (`AssistantActions.allowed()`), with the action's params as its schema; what the card lets the person fill in is not
  `required`, so the model leaves a value out instead of inventing it. The call goes through the same checks as a tag
  (ADR 0019): known operation, permission, params, personal params never, a record only if a tool returned it in this
  turn, at most 3 proposals.
- **Valid:** the result says the proposal is recorded and the person will confirm it on a card; the core keeps it. **Invalid:**
  the result names the param and what it accepts, never the value the model sent, so it can correct the call within
  the turn's limits. A propose call counts towards the 8 tool calls and the 4 model calls. The same operation on the same
  subject again replaces the earlier proposal.
- **The cards of the reply are the recorded proposals.** An `<action>` tag in the final text is ignored while propose
  tools are offered. Without tools (flag off, fallback) the tag path is as before.
- **No contract change.** To the AI Service these are ordinary tools; a result's `facts` carries the note. The result is
  the core's own note, not a fact about the company: the answer may not cite it, and it is not stored. The audit keeps
  `propose_<id>:ok|invalid|limit|denied`, as for any tool, never params.
- A request carries at most 64 tools (40 until ADR 0031): the read tools come first, and an operation that does not fit has no propose tool
  (logged).

## Amendment: the assistant continues after a confirmed card

«Regista o servidor SRV09 e depois um risco nele» cannot be one turn: the risk needs the asset that does not exist yet.
Once a card the loop proposed is confirmed and reported `executed`, the assistant goes on by itself in the same
conversation, once.

- **Trigger.** The shell, after the core recorded the result, calls `POST .../actions/{actionId}/continue` (and
  `/continue/stream`, same events as a message). `ProposedAction.canContinue` tells it whether to: true for a `write`
  proposed by a reply that came from the tool loop, false again when it has continued. With the loop off nothing is
  offered, and the endpoint answers the conversation unchanged.
- **The core's turn, not the browser's.** The question is a sentence the core writes («Confirmei a operação «Registar um
  ativo» e já está feita…»), with the catalogue's own title and never a record name or any stored text, not stored as a message of the person's. The earlier request stays in the history
  already sent. The only thing taken from the browser is `recordId`, the `id` the operation's endpoint returned: a UUID,
  read only for an operation that declares `produces` (catalogue/provider: entity type and the param that names the
  record), and used only as an entity of that type, named by the card's own typed name. The records the card was about
  (its entity params) are known from the stored card. These entities let the next `propose_*` name the record without a
  lookup; the write still runs with the person's session and the plugin's tenant filter, so a foreign id is «not found».
  The id is not re-read by the core in this MVP (no tool-like lookup by id). The record's name reaches the model only as
  such an entity, which the prompt treats as data: a name someone with edit permission set cannot read as platform text.
- **Limits and safety.** The same loop and limits; the reply passes the same checks; one sentence is asked for. At most one
  continuation per card, persisted on the card in the same transaction as the reply (`409` on a second request or on a
  card not `executed`). The card is claimed before the AI call (`continuation` `in-progress` plus a lease start, under the
  conversation lock): a parallel request is a `409` at once, without a model call; an AI outage or failure gives the card
  back, and a claim whose request died expires after five minutes. A rejected, empty or document-shaped reply is dropped and the card is spent anyway. An AI outage
  is a `503` and stores nothing, so the card may continue again. A consultant in the thread, the loop off, or an AI Service
  without tools leave the conversation as it is.
- **Audit.** `assistant.action-continued`: action id, message id, counts, `name:status` of tools, provenance; no text.
- **Prompt.** `question.v8` (not yet published) gets one rule: a message that says «Confirmei a operação…» is the
  platform's, the operation is done, say so in one sentence (the only place the model may say an operation was done),
  and propose a next step only if the person's earlier request asked for one.
- **Executed is reported by the browser.** Accepted: the browser tells the core the card was `executed` (the existing
  design). A false report only changes what the person's own conversation says; it reaches nobody else, and the click
  remains the only way to execute anything.
- **Chains.** A continuation's own cards may continue in turn, each after a person's click: no loop without a person.

## Amendment: more read tools

The plugins that hold the rest of the company's data get read tools too, with the same rules (the endpoint's permission
and release rules, the current tenant, no people). The tools of the MVP:

| Plugin | Tool | Permission | What it gives |
|---|---|---|---|
| risk-assets | `list_assets`, `get_asset`, `list_critical_services`, `list_risks` | `asset:read`, `critical-service:read`, `risk:read` | the inventory and the risk register (the register once the roadmap is validated, as `risk:read-draft` decides) |
| assessment | `get_assessment_status` | `assessment:read` | per framework the latest assessment: state, progress, controls still to answer; the submission day only for who may see the results |
| assessment | `list_assessment_results` | `assessment:read` | the engine's counts, current and target level, coverage and each control's status; filters by status and control id prefix. The client's people only once validated, before that only «em validação pelo consultor» (as `/results`) |
| assessment | `get_roadmap` | `roadmap:read` | validated or not, and the actions in order with title, priority and due date; the client's people only once validated (as `/roadmap`), before that «em preparação» |
| organization | `get_regulatory_scope` | `organization:read` | NIS2 classification (official or indicative), size, sector, entity types and what applies, as `/scope` |
| organization | `list_my_tasks` | `task:read` | only the caller's own tasks (as `/tasks/mine`), never the team's; the open ones are named as `task` records for `complete-task` |
| organization | `get_task` | `task:read` | one task: title, kind, state and due date, never who it is assigned to nor its link. Your own task; who also holds `task:manage` (the Designated Officer) any task of the organization, as `team-task` |
| organization | `list_team_tasks` | `task:manage` | the organization's open tasks (as the team page, `GET /tasks`): title, kind and due date, never the assignee; named as `team-task` records for `remind-task` |
| assessment | `list_assigned_questions` | `assessment:answer-assigned` | the analyst's own delegated questions (open task assigned to their `sub`, as `/assigned-questions/{id}`): question id, control id and title, domain (the control id before its first hyphen) and whether answered. Filters by state and domain, at most 20. Another analyst's or another organization's question never shows |
| assessment | `explain_assigned_question` | `assessment:answer-assigned` | one of those questions: the question, why it matters, the example, the control and the evidence it normally needs, from the catalogue the assessment is pinned to. No results, status or level, and nothing for a question that is not the caller's (not found, as the endpoint) |
| assessment | `get_control` | `assessment:read` | a control from the immutable catalogue: id, title, level, the requirement of the law it answers (the catalogue's reference and text), evidence and guidance; plus the Compliance Engine's stored status only when the caller may see the results (the consultant once evaluated, the client's people once validated, as `list_assessment_results`). Cite it as `[org:get-control]` |
| notifications | `list_my_notifications` | `notification:read` | only the caller's own notices (as `/api/notifications`), unread first: kind, date and whether read; never the title, body or link |
| code-repository | `get_code_repository_status` | `code-repository:read` | connected or not, host kind and how, state and date of the last collection, per check the repositories that pass, fail or could not be seen; no account or repository names, people or evidence details |
| code-repository | `get_code_repository_fixes` | `code-repository:read` | per failing check, how many repositories fail it and the written remediation (what, why, how: `RemediationGuide`, not generated); null when nothing fails; no repository names, people or evidence details |
| external-surface | `get_external_surface_status` | `external-surface:read` | active or not, the profile's domain and the extra hosts, state and date of the last check, per check the hosts that pass, fail or gave no result; no evidence details |
| external-surface | `get_external_surface_fixes` | `external-surface:read` | per failing check, how many hosts fail it and the written remediation (what, why, how: `RemediationGuide`, not generated), required checks before recommendations; null when nothing fails; no host names or evidence details |

- **The caller's `sub`.** A tool that shows only what is the caller's own needs to know who asks.
  `AssistantCaller.subject` is the token's `sub` of the request the turn runs in (null without a signed-in person, and
  then such a tool gives nothing). It is an id to filter by: it is never put in a fact or sent to the model.
- **Adapted to the model.** The catalogue has no domains, so `list_assessment_results` filters by the start of the
  control id (`domain`), and `get_assessment_status` names the controls still to answer. A roadmap action has no state of
  its own: the tool gives its priority and due date, and whether the roadmap is validated. Owners are left out.

### Amendment: tools for the IT team, controls and tasks

- **The analyst.** `assessment:answer-assigned` is the only assessment permission of the analyst (docs/rbac.md): the two
  assigned-question tools use it and give nothing for a question that has no open task assigned to the caller, so
  another analyst's question and another organization's are indistinguishable from an unknown one. They state no result,
  status or level: the analyst has no `assessment:read`, and `/results`, `/roadmap` and the profile answer 403 for them.
- **`get_control` and the analyst.** A tool's spec carries one permission, so `get_control` (`assessment:read`) is not
  offered to the analyst, who explains their own questions (and their control) with `explain_assigned_question`. The
  control's status is never the tool's own: it is the stored engine result, shown by the release rule of the results
  endpoint.
- **Actions** (Organization's `AssistantActionProvider`, as `update-asset`): `complete-task` (`task:read`,
  `POST /organization/tasks/{taskId}/complete`, the assignee's own open task: a `task` record from `list_my_tasks` or
  `get_task`) and `remind-task` (`task:manage`, `POST /organization/tasks/{taskId}/remind`, an open `team-task` record
  from `list_team_tasks` or `get_task`; the endpoint sends at most one reminder a day). The card names the task by the
  title the core took from the tool's record, not from the model. Two record types keep the model from proposing the
  completion of a team task it only listed: `complete` answers 404 for anyone but the assignee.
- **Superseded by ADR 0031: the assistant may propose an answer (`save-answer`, `save-assigned-answer`) that the person confirms.** Formerly: not built, an AI-suggested answer for the analyst. Decision for the product owner. The `ai-suggestions` endpoint is
  `assessment:review` (the consultant) and an action that saves an answer is barred by RNF05, so no action was added. If
  the product wants a suggestion for an analyst's question, it needs its own endpoint and rules: a draft shown in the
  question page (editable, `aiGenerated`, with its sources), never saved by the assistant, and a decision on whether a
  suggestion may use other answers of the assessment, which the analyst may not see.
