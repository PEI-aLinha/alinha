# Legal assistant (RF21)

The panel "Perguntar ao assistente" answers a free-form legal question in plain European Portuguese, using **only**
the platform's reference legislation for anything it says about the law, marks the answer as AI-generated and lists the
excerpts it used. When the legislation does not cover the question, it says so and points to the consulting team in the chat. The
chat adds three things to this (ADR 0018, 0019): labelled answers that are not legal claims ("Answer kinds"), operations
it proposes and the person confirms ("Actions"), and the way to the consultant ("Contacting the consultant").

## Flow

1. A page mounts the `LegalAssistant` panel from `@alinha/ui` (`assessment`'s question page and `organization`'s
   regulatory scope do), only when the user has `assistant:ask` (`useHost().can`). It is presentational: the host page
   passes `onAsk`, which calls `POST /api/ai/assistant/ask` with `useHost().api` and maps any failure to the API's
   Portuguese problem detail (`errorMessage`).
2. `AiAssistantController` trims the question, refuses one that is empty, has no letters or is over 1000 characters
   (`422`, `VALIDATION_FAILED`), and calls `AiGateway.ask`.
3. `QuestionContextBuilder` resolves the page's `framework`, `controlId` and `catalogueVersion` from the catalogues and
   adds the control's title and the text of its requirements. The version is the one the page was made with (an
   assessment keeps its own, RNF18); without it, the newest. An unknown framework, control or version is a `422`
   (`UNKNOWN_CONTROL`): they are typed request fields, never taken from the question.
4. The gateway redacts the context (see "What leaves the core") and calls the AI Service's `POST /v1/drafts` with task
   `question`.
5. The AI Service searches its legislation index, sends the excerpts with the question, and answers with `question.v4`
   (the person's history and the organization's own data, when sent, come as untrusted data; ADR 0016, 0017).
   A follow-up is also searched together with the person's previous question (see "Conversations").
   `sources` holds the references of the excerpts the answer cites — and nothing else. When it cites none, the service
   replaces the text with its own "não tenho essa informação; pergunte à equipa de consultoria" and sets `notAnswered`.
   A valid action proposal survives this: the text is replaced, the card stays.
6. `AiOutputChecks` refuses an answer whose `notAnswered` is `true` with sources or with a blank text, and only
   accepts the not-answered outcome on the question path: a roadmap draft with no sources is still a failure. On the
   question path an answer with no source at all is accepted only when the service declares it `guidance` or
   `conversation` (see "Answer kinds"); any other uncited answer is `NO_SOURCES` as before.

## What leaves the core

The question is written by the person, and it is the question — with the control's text — that goes to the AI Service.
Before it leaves, `Redactor` (RNF13) removes what a pattern can find in every string: e-mails, Portuguese NIFs (check
digit verified), phone numbers, IBANs (mod-97 verified) and secrets. **It cannot remove names, addresses or other
identifiers nobody declared**, because there is no pattern for a name. `AiQuestionRequest.personalData` is the hook for
a caller that knows such values; no caller supplies any today — the core knows the tenant id, not the person's name,
and the organization's name belongs to the organization plugin. This is accepted for FR21 (ADR 0011): the panel tells
the person not to type personal data. The one-off panels store nothing; the chat stores its conversations per person
and organization, deleted on request and after 180 days without activity (ADR 0016). The audit trail keeps the
provenance only, never the text.

## Citations match exactly

A source counts only when a bracketed citation equals an excerpt's reference (case and spacing aside): a citation that
adds or drops a word or a number — `artigo 27.º` against `artigo 27.º, n.º 1` — is not a source, and an answer with no
source is not answered at all. The matching is shared with the roadmap (#197) and is deliberately not loosened. The
question prompt (since `question.v1`, with a worked example in `question.v4`) asks the model to copy each reference exactly as printed; that reduces near misses but does not
guarantee them, so a near miss surfaces as "não tenho essa informação" pointing to the chat rather than as a
citation nobody can check.

## Why a not-answered answer carries no sources

An answer without sources is a failure, not a fallback, and a "not sure" answer that still cites something would be a
guess dressed as an answer. The AI Service produces that text itself; the core does not compare it with a copy of the
constant (an LLM reply never matches byte for byte), it checks the flag, that `sources` is empty and that `text` is
not blank.

## What is audited

One event per answer: action `ai.assistant-answered`, entity type `assistant`, a fresh `entityId`, and the provenance
(model, prompt version, sources, generation date) plus `notAnswered`. **Never the question or the answer**: the
question is what the person typed and may hold personal data.

## Conversations (#350, ADR 0016)

`AiQuestionRequest.history` carries the conversation's earlier turns, oldest first. `QuestionContextBuilder` sends the
latest 10 (never starting with an answer; each redacted, then cut to 1000 characters) under
`context.untrusted.history`. The question prompt (`question.v2` onwards) uses them only to understand what a follow-up refers to: an earlier answer is never a source.
The panels on the question and scope pages send no history; the shell's «Assistente IA» chat stores the conversations
in the core and sends it (ADR 0016 replaces the "ephemeral" part of ADR 0011).

The chat's API is the core's (`core.aigateway.internal.conversation`), under `/api/assistant/conversations`
(`GET`/`POST`, `PATCH`/`DELETE /{id}`, `POST /{id}/messages`, `POST /{id}/review`, and for ADR 0018/0019
`POST /{id}/handoff`, `/reply`, `/handback` and `/actions/{actionId}/result`, and for wave 2
`PUT /{id}/messages/{messageId}/feedback` and `POST /{id}/policy-draft`, below), with `conversation:read` and
`conversation:write` (consultant, responsible, analyst) and `conversation:review` (consultant, which also covers
`reply` and `handback`). The tables are
`core.assistant_conversation` and `core.assistant_message`; conversations without activity for
`alinha.assistant.retention` (180 days) are deleted at `alinha.assistant.retention-cron`. (The portfolio assistant's
conversations have their own pair, below.) A reply to a request for a
draft is held for review: the client gets a notice instead, another consultant (never the owner) may edit and approve
it, and the core publishes `ConversationSubmittedForReview` / `ConversationReviewed`. What is held is decided in layers
(ADR 0016): every reply of a policy draft; `ReviewRule` on requests to write a document and the question after one,
and on replies shaped like a document (headings, letter lines, blanks to fill in) whatever was asked; and
`question.v4` refuses to write documents in a question conversation. A refused answer is audited as
`ai.assistant-rejected`, like the page assistant's. The question and its reply are stored
together after the AI answers: when the AI is unavailable nothing is stored. The audit trail never holds the text.

## The portfolio assistant (ADR 0028, ADR 0029, ADR 0030)

A second assistant for the consultant's whole portfolio, at `/portfolio/assistant`. It answers questions
across the clients in the token's `tenants` claim («que clientes precisam de mim primeiro?»).

- **Endpoints**, under `/api/assistant/portfolio/conversations` and all `portfolio:read` (consultant): `GET`, `POST`,
  `GET`/`DELETE /{id}`, `POST /{id}/messages`, `POST /{id}/messages/stream` (progress, like ADR 0020) and
  `POST /{id}/actions/{actionId}/result` (what the consultant did with a card, ADR 0030). They are
  tenant-agnostic (no `X-Alinha-Tenant`): the conversations belong to the person (`owner_sub`), another person's id is a
  404, and the tables are `core.portfolio_conversation` and `core.portfolio_message`.
- **Tools.** `clients_summary` (one line per client, at most 15) and `client_overview`, plus every read-only tool of the
  core and the plugins as `client_<name>` with a required `organization_id`. The core checks that id against the token's
  claim (anything else is the same `invalid`) and runs the tool as that client, with the consultant's permissions there,
  in a read-only transaction. Each result is its own section, labelled with the client's name. The AI Service uses the
  prompt `question.v14` (v11's rules for proposals, which never merge or compare clients unless asked, plus rules J and K that v12 gave the other roles; `v10` and `v11` stay as published). It has no rule L (below): the portfolio assistant has no side panel yet.
- **Proposals for a client (ADR 0030).** The assistant has the same `propose_<operation>` tools as a client's own assistant, each
  with a required `organization_id` first. The core checks it against the token's claim (anything else is `invalid`, with
  no card and nothing revealed), builds the card as that client (same catalogue, same validated fields, same
  pre-fill rules), and checks the consultant's permission for the operation there (`denied` otherwise). The card names
  its client (`organizationId`, `organizationName`), is stored with the answer, and nothing runs until the consultant
  confirms it: the page makes the card's request with `X-Alinha-Tenant: <organizationId>` (that client's endpoint checks
  the permission and audits the write in the client's trail), then reports `executed`, `dismissed` or `failed` on
  `.../actions/{actionId}/result` (once only; `409` after). Without a client named, or when the name fits several, the
  assistant asks which one. A card never covers two clients. At most three proposals per answer; no continuation after a
  card, and no `mark-notifications-read` (about the person).
- **Retention.** Conversations with no activity for `alinha.assistant.portfolio-retention` (180 days) are deleted at
  `alinha.assistant.portfolio-retention-cron` (03:45 Europe/Lisbon), audited by counts only. Their audit table
  (`core.portfolio_audit_event`) keeps the entry and pseudonymises the actor after a year.
- **What it cannot do.** It writes nothing by itself: it only proposes cards (ADR 0030) and never confirms one; it has no handoff, since the person is already the consultant; it never reads another
  consultant's clients or the tools about the person themselves (`list_my_tasks` and the like); and a client's data
  never reaches it unredacted (RNF13). Its writes (create, delete, message, the outcome of a card) are audited in `core.portfolio_audit_event`
  with ids and flags only (RNF04).

## Where the chat is (ADR 0022)

The shell shows the same chat in two places. «Assistente» (`/org/<org>/assistant/<conversation>`, and the same under
`/portfolio/<org>`) is a full page in the menu; the floating panel is on every other page. Both need
`conversation:read`. Links with `?chat=<id>` to an area's index open the page. A question asked on the page carries no
`page.route`. One line under the composer says the replies are AI-generated; replies carry no badge of their own.

## Progress while the assistant works (ADR 0020)

`POST /api/assistant/conversations/{id}/messages/stream` takes the same body as `.../messages` and runs the same
`Conversations.send` (permission, tenant, audit, held for review, handoff). It answers with Server-Sent Events:
`event: status` (`{"stage":"retrieving"|"drafting"|"verifying"}`, no text; and, before each tool run, ADR 0023,
`{"stage":"consulting","label":"A consultar: <tool>"}`), then one `event: message` (the plain endpoint's JSON) or
`event: error` (its problem JSON). No model token is ever streamed: the reply is validated and
stored before any of it is written. `422` is refused as a normal response before the stream starts, and a client that
disconnects does not cancel the work. The shell (`frontend/shell/src/assistant/stream.ts`) shows the stage under the
pending question and falls back to the plain request if the stream fails before its first event.

## Answer kinds (RF21 as amended, ADR 0019)

Every answered reply of the chat has an `answerKind`, derived from what the answer really cites, never chosen by the
model. The AI Service derives it and `AiOutputChecks` derives it again:

| Kind | What it is | Cites |
|---|---|---|
| `legal` | says something about the law | legislation excerpts (`[<reference>]`), checked as always |
| `organization` | says something about the company | only `[org:<id>]` sections the request sent (ADR 0017) |
| `guidance` | general good practice; the shell draws a fixed «Orientação geral — não é aconselhamento legal» line, no sources shown (ADR 0022) | nothing; must make **no** legal claim (`makesUncitedLegalClaim`, same rule as ADR 0017) |
| `conversation` | a greeting, thanks or a clarifying question | nothing |

A `not answered` reply has no kind and keeps the platform's own sentence. RF21 said "apenas na legislação de
referência": the amendment is that the assistant may also give labelled guidance that claims nothing about the law,
and may talk. Nothing about the law is said without a citation, and invented citations are still refused. The tests
for it are `DefaultAiGatewayAssistantTest` and `AiContractValidatorTest`.

## Actions and the confirmation flow (ADR 0019)

The chat can **propose** an operation (open a page, register an asset, start an assessment...). It never executes one.

1. **The catalogue.** `contracts/assistant/actions.v4.yaml` (shipped in the core jar, read at runtime, like
   `contracts/ai`) lists the operations: id, kind (`navigate` or `write`), a Portuguese label, an English description for
   the model, the permission, the request the shell will call (`method`, `path` with optional `{param}` placeholders)
   and typed params (`string`, `integer`, `enum`, with limits). A plugin adds its own by contributing an
   `AssistantActionProvider` bean (same spec shape, `core.aigateway`), with no core change. Risk & Assets does, for
   `update-asset` and `update-service` (below); Organization, for `complete-task` and `remind-task`.
2. **What is offered.** `AssistantActions.contextActions()` lists the specs the **caller** may use (`Permissions.has`;
   `open-page` only for the pages the caller may open, from `pagePermissions`) as `context.assistant.actions`, with
   `canHandoff` and the page's `route` (a typed field validated against `^[A-Za-z0-9/_:.-]{0,200}$`). It sits beside
   `untrusted`, not in it, and carries no personal data. Only the chat sets `includeAssistantActions`: the one-off panels
   never offer actions.
3. **Validated again.** The AI Service returns at most 3 `proposedActions` (`actionId`, `params`). The core trusts none:
   the id must be known, offered in this request and permitted to the caller; params are checked against the spec
   (type, enum, range, length; nothing coerced or cut); unknown params are dropped; a `personal` param (e-mail, NIF,
   phone) is removed and listed in `personalParams`, because the person types it in the card (RNF13); a missing required
   param drops the proposal. An invalid proposal is dropped and only the count is logged.
4. **The card.** Each survivor becomes a `ProposedAction` with a new id, the label as title, a Portuguese `summary`
   built by the core from the validated params (never AI text), for `navigate` the `route`, for `write` the
   `request {method, path, body}` (placeholders filled and URL-encoded, the body without them) and `state: pending`.
   Only the owner sees the cards.
**The card is a form.** A `write` card carries `fields` (the params that are neither personal nor part of the request path), with the
proposed values. A missing or invalid required value no longer drops the proposal: the field is empty and the person fills
it in. The shell sends the values the person confirmed to the plugin's endpoint and reports them with `executed`; the core
keeps those that fit the spec, for the card's record. A newer proposal of the same operation about the same thing marks the
pending card `superseded` (a card that names nothing yet counts as the same thing), and two such proposals in one reply
become one card. After it runs, the card keeps its details and links to the page (`resultRoute`).

5. **The click.** The shell shows the card; on confirmation it calls `request` with **the person's own session**
   (so the plugin's `@RequiresPermission`, tenant filter and audit apply as for any click; the write is audited by the
   plugin as the person's) and reports the outcome with `POST .../actions/{actionId}/result` (`executed`, `dismissed`,
   `failed`). The core stores the state, audits `assistant.action-<outcome>` with the action id and the conversation id
   only, and refuses a second report (`409`): a state is final.

**Changing an existing record (ADR 0023, amendment).** A param may declare the kind of record it names
(`AssistantParamSpec.entity`). The model never decides which: the value must be the id, or the unique exact label, of an
`AssistantEntity` that a tool returned **in this question**; the core puts the id in the request and the label on the
card, and drops anything else. Such actions are offered only when the tool loop runs, a `PATCH` with nothing to change
is dropped, it sends only the values it has, and two proposals about one record are one card. Only descriptive
attributes can change.

What the AI never does: **validate** results or roadmaps (the consultant's explicit act, RNF12), **connect** external
systems (credentials and OAuth stay in the plugin's page, RNF09), **authorise** a domain (ADR 0009), set a control status
or level (Compliance Engine only, RNF05), or see a personal value. A confirmation card is not an approval.

**Answers and triage (ADR 0031).** The one exception to «the AI never answers»: the assistant may *propose* a person's answer to a
question of the assessment (`save-answer`, `save-assigned-answer`, with a reason) and the card is the person's to edit and confirm;
only then is it saved, and a status still comes only from the Compliance Engine. Prompt `question.v15` goes question by question,
takes the answer from the person's words, never says «saved» before the card is confirmed, asks for the person's own words before a
destructive operation (remove a member, delete an asset or service, archive a risk, cancel a task, undelegate a question) and
proposes at most three cards per answer. For a validation the assistant summarises with the triage tools and *suggests* validating or
returning with a draft message: the click is the consultant's. A request carries at most 64 tools and 64 context actions (a tool's name
is `propose_` plus the action id, at most 64 characters).

## Card details and personal fields (wave 2)

A `ProposedAction` carries what the card lists, built by the core from the catalogue (`label`, `valueLabels` of
`actions.v4.yaml`), never from AI text: `details` (`[{label, value}]`, one line per validated param) and
`personalFields` (`[{name, label}]`). A reply stored before this reads with both empty; its `summary` still says what
it does.

## Feedback on replies (wave 2, ADR 0020)

The owner rates an assistant reply with a thumbs up or down and, for a down, a reason (`wrong`, `incomplete`,
`not_useful`, `unclear`, `other`): `PUT /api/assistant/conversations/{id}/messages/{messageId}/feedback`
(`conversation:write`). Only the owner (`404` for anyone else, a consultant included), only an assistant reply the
owner can read (`422 MESSAGE_NOT_RATABLE` for a user message; a held reply is a `404`, it is a notice to the owner),
and rating again replaces the rating. It is stored on the message (`feedback_rating`, `feedback_reason`,
`feedback_at`) and served in `ConversationMessage.feedback` to the owner only. The audit event
`assistant.message-rated` is written in the same transaction with the message id, the rating and the reason: never the
text. `GET /api/assistant/feedback/summary` (`conversation:review`) gives the consultant counts for the organization of
the request: `{up, down, reasons: {wrong, incomplete, not_useful, unclear, other, none}}`, every reason always present.

## Sources (wave 2)

`GET /api/assistant/sources?reference=` (`assistant:ask`) shows the text behind a citation. The reference must be one
`KnownSources` lists (`404 SOURCE_NOT_FOUND` otherwise, also when the AI Service does not know it); the call goes
through `AiGateway.excerpt` to the AI Service's `GET /v1/excerpts` (the gateway is the only caller, RNF11), reusing the
circuit breaker, and answers `{reference, text}`, the text cut at 20 000 characters. A failure is `502 AI_UNAVAILABLE`.
Only public legislation text leaves the AI Service: no tenant data goes in.

## The consultant's inbox (wave 2)

`GET /api/assistant/handoffs` (`conversation:review`, `@TenantAgnostic`, ADR 0010) lists the conversations waiting for a
consultant (`handed_off` with the handoff active), oldest first, across the organizations of the token's `tenants`
claim. Like the notifications' portfolio it uses `AssignedTenantReads.readEach`: each organization is read as itself, in
a read-only transaction, so the tenant filter applies; a token without assigned organizations gets an empty list. Each
item is `{conversationId, organizationId, organizationName, reason, handedOffAt}`: no text and no owner. The core holds
no organization names, so `OrganizationNames` reads the «Nome» fact of the `organization` assistant context provider
(ADR 0017); without it the name is «Organização».

## Guided policy drafts (wave 2, RF23, ADR 0020)

`GET /api/assistant/policies` (`assistant:ask`) serves `contracts/assistant/policies.v1.yaml` (shipped in the jar, like
the actions): `[{id, title, description, legislation, questions: [{id, label}]}]`. A conversation of kind `policy_draft`
(`POST /api/assistant/conversations` with `{"kind":"policy_draft"}`) takes
`POST /api/assistant/conversations/{id}/policy-draft` (`conversation:write`, owner only) with
`{policyType, answers: [{questionId, answer}]}`:

- `404` when the conversation is not the caller's, `409 CONVERSATION_NOT_POLICY_DRAFT` when it is not a policy
  conversation (or a consultant is in the thread), `422` for an unknown policy type, a question that is not the
  policy's, a repeated question, an answer over 500 characters or no answer at all (blank answers are dropped: the
  draft leaves a visible placeholder for what the answers do not say).
- The core calls `AiGateway.draftPolicy`: task `policy`, `context.policy` is the catalogue entry (trusted) and
  `context.untrusted.policy.answers` the person's answers (data, never instructions), redacted like the rest (RNF13).
  The output is checked as every free-text draft: AI label, contract, at least one known legislation source, each cited
  in the text, no citation that is not a source; `[Nome da empresa]`-style placeholders are left alone.
- The reply is **always held for a consultant** (RNF12, ADR 0016): the owner gets the conversation back in
  `awaiting_review` with the held notice «A aguardar que a equipa de consultoria verifique e aprove.» and reads the text
  only after another consultant approves it (`POST .../review`); `ConversationSubmittedForReview` is published. The one
  exception is the existing one: a consultant's own conversation is not held, there is no client to protect.
- Nothing is stored when the AI Service fails or its draft is refused: `502 AI_UNAVAILABLE` (a refusal is audited as
  `ai.assistant-rejected`). Audited as `assistant.policy-drafted` with the message id, policy type, number of answers and
  the provenance, never an answer or the draft.

## Contacting the consultant (ADR 0025, ADR 0018)

The consultant is reached **in the chat**, never by e-mail (ADR 0025, which amends ADR 0021). The core hands the
conversation off, the consultant answers in the thread, and the person gets one `notice` in plain Portuguese:
«Passámos a conversa à equipa de consultoria. Um consultor vai responder aqui assim que possível; até lá, o assistente
não responde.» The handoff happens:

- **When the person types a request** that `HandoffRule` recognises («quero falar com um consultor»): the AI is not
  called, the message is stored and `ConversationHandoffs.handOff` runs in the same transaction and under the same lock (reason
  `requested`). `assistant.message-sent` and `assistant.conversation-handed-off` are audited and `ConversationHandedOff`
  is published.
- **When the AI Service signals `out_of_scope` or `low_confidence`** (`handoff {suggested, reason}`, from deterministic
  rules, never the model's confidence) **and the answer fits the signal** (`AutoHandoffRule`): `out_of_scope` only when
  the answer is an actual non-answer (`notAnswered`), `low_confidence` only for a legal answer (`answerKind: legal`) with
  weak sources. A greeting, thanks or a very short message (fewer than 4 letters, or a short pleasantry such as «olá»,
  «ok», «obrigado») never hands off, whatever the signal. Then the core hands off by itself after storing the reply,
  with that reason; the audit details add `auto: true`, and the notice is the automatic one, not the typed request's:
  «Não consegui responder a isto com segurança. Passámos a conversa à equipa de consultoria; um consultor responde aqui
  assim que possível.» A conversation a consultant is already in gets no second notice or event. `sensitive_topic` (and
  `requested` from the model's tag alone) only sets `handoffSuggested`: the conversation stays open.
- **When the person clicks** «Falar com a equipa de consultoria» at the bottom of the chat, which calls
  `POST /{id}/handoff` (owner, `conversation:write`; an optional note).

No e-mail is involved anywhere in the chat: `GET /assistant/conversations` no longer returns `consultantEmail`.
While a conversation is handed off:

- **What happens.** Status `handed_off` (`handoff {reason, at, active}`), every existing message is marked `shared` (the
  consultant sees the whole thread), a `notice` message tells the person in Portuguese, `ConversationHandedOff` is
  published and `assistant.conversation-handed-off` is audited (reason and flags, never text).
- **The consultant.** `POST /{id}/reply` (`conversation:review`, only while handed off, never in their own conversation:
  `403 CONVERSATION_SELF_REVIEW`; `409 CONVERSATION_NOT_HANDED_OFF` otherwise) writes a `consultant` message, shared.
  `POST /{id}/handback` returns the conversation to `reviewed` (`active: false`, a notice, `ConversationHandedBack`) and
  the assistant answers again. If a held reply is still waiting, the conversation goes to `awaiting_review` instead, so
  it stays reachable for `POST /{id}/review`, which also accepts a handed-off conversation that holds a reply (approving
  it keeps the consultant in the thread until the hand back).
- **The AI never sees** consultant messages or notices: the history sent to the AI is the question-and-answer pairs the
  person was shown, as before.
- **Visibility.** Reviewers list their own conversations, the ones awaiting review, the reviewed ones and the handed-off
  ones. Retention (180 days without activity) deletes a handed-off conversation like any other.

Events: `ConversationHandedOff`, `ConversationHandedBack`, `ConversationConsultantReplied` (ids and reason only; see
`docs/events.md`). No plugin consumes them yet: the notifications plugin is the natural one.

## The organization's own data (ADR 0017)
The chat's question also carries what the plugins know about the organization: each `AssistantContextProvider`
(organization profile, assets, risks, assessment) returns a few facts when the caller may read that data. They go
under `context.untrusted.organization`, capped and redacted like the rest. Prompt `question.v4` (v3 plus a worked example) cites them as
`[org:<id>]`; the gateway accepts only sections it sent, and the chat lists them under «Fontes» as «Dados da
organização: <label>», apart from the legislation. Compliance status still comes only from the Compliance Engine.

## The consultant's client briefing (ADR 0024)

`GET /api/assistant/briefing` (`conversation:review`, tenant from the token and `X-Alinha-Tenant`) returns a facts-only
dossier of the client: a section per plugin that has something for the caller (`organization`, `assessment`,
`risk-assets`, `code-repository`, `external-surface`), the core's `conversations` waiting for a consultant and the
`changes` of the last 7 days, and rule-ordered `nextActions`, each with a reason. A plugin adds a section with a bean of
`core.aigateway.AssistantBriefingProvider`, reading its own data with its endpoints' permissions; it returns null for a
caller who may not and never people, contacts or NIF. For a reviewer the briefing is also one context section
(`org:briefing`, one fact per section) and the tool `get_client_briefing` (`section` for one section's items).
`POST /api/assistant/conversations/{id}/suggest-reply` asks the question path for a draft reply to the client's last
question; the consultant edits it and sends it with `/reply`. Nothing is stored; `assistant.reply-suggested` records ids
and provenance only.

## Tools (ADR 0023)

With `alinha.assistant.agent.enabled=true`, a chat question may look the company's data up before it is answered.
Policy drafts and the page panels do not. The core runs the loop (`AssistantAgent`) and the tools, with the caller's
permissions; the AI Service does one retrieval and one model call per `POST /v1/agent/turns` and never reaches platform
data (RNF11, details in `ai-service/README.md`, "Tool calling").

In the compose stacks the property is set by `ALINHA_ASSISTANT_AGENT_ENABLED` (`deploy/DEPLOYMENT.md`): off, except in
the local demo.

**Adding a tool** (a plugin): a bean of `core.aigateway.AssistantTool` in its `internal` package.

```kotlin
@Component
class OverdueTasksTool(private val tasks: TaskRepository) : AssistantTool {
    override val spec = AssistantToolSpec(
        name = "list_overdue_tasks",                       // [a-z][a-z0-9_]*, unique
        label = "Tarefas em atraso",                       // what the person reads
        description = "Lists the organization's overdue tasks.", // for the model, English
        permission = AssistantPermissionSpec("task", "read"),    // the endpoint's own
        params = listOf(AssistantParamSpec("limit", AssistantParamType.INTEGER, minimum = 1, maximum = 20)),
    )

    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? = ...
}
```

The rules are in the interface's KDoc: read-only, current tenant, same permission and release rules as the plugin's
endpoint, facts and no people. The model's arguments reach `call` already checked against the spec.

The plugins' tools of the MVP (`list_assets`, `get_asset`, `list_critical_services`, `list_risks`, `get_assessment_status`,
`list_assessment_results`, `get_roadmap`, `get_regulatory_scope`, `list_my_tasks`, `list_my_notifications`,
`get_code_repository_status`, `get_external_surface_status`, `get_code_repository_fixes`, `get_external_surface_fixes`
(written remediation for failing checks, not generated by the model), `list_integration_suggestions`) and the ones for the IT team, controls and tasks
(`list_assigned_questions`, `explain_assigned_question`, `get_control`, `get_task`, `list_team_tasks`) are listed in
ADR 0023 ("more read tools"). `get_audit_readiness` (dashboard-reports, `dashboard:read`) gives the same figures as the "Pronto para auditoria" page: per framework its state, coverage and open gaps, the automatic checks that pass or fail, and what the team still owes (gaps, overdue actions, next deadline); it only reads, so a status never comes from the model. The page offers it as "Resumir com IA" (`InlineAi` in `@alinha/ui`, with `useInlineAssistant` from the plugin SDK): the page asks the agent one fixed question in a fresh conversation (so the tools are available). The person can answer the AI right there (a follow-up goes to the same conversation, up to four) or press "Continuar no chat", which opens the chat on that conversation (`?chat=<id>`, `useContinueInChat`); closing the answer, or leaving the page, deletes the conversation; only the latest exchange is shown (a follow-up replaces the answer, which stays dimmed until the new one arrives) and the block grows and shrinks smoothly (`SmoothHeight`), so the page does not jump, so these answers are AI-labelled and never kept in the person's history unless they were taken to the chat (the audit trail still records the AI call). It needs `conversation:write`, which all three roles hold. From the portfolio (no active organization) a page may ask in one client's own conversation: `useInlineAssistant('organization', tenantId)` sends `X-Alinha-Tenant` for that client (`withTenant`, exported by the SDK), with a `tenantId` that must be one of `useHost().organizations` (anything else fails before a request, and the backend still checks the token's `tenants` claim, ADR 0002). The consultant's "Fila de revisão" (`/portfolio/review`) uses it for its per-row "Pré-revisão com IA"; such a block has no "Continuar no chat". `get_access_review_status` (organization, `member:read`) says whether the periodic access review is up to date (last confirmation, how many people it covered, next due date; a count, never names). The review itself is the team page's "Revisão de acessos" card: confirming records it, audited, every three months. `list_integration_suggestions` (risk-assets, `asset:read`) lists the pending proposals from the
integrations and from the organization's profile (sector and size, origin "perfil da organização") with their ids; risk proposals only with `risk:read-draft`; the proposed level is the matrix's reading of the
proposal's own likelihood and impact, never invented by the model. Four write actions act on them: `accept-asset-suggestion`
and `dismiss-asset-suggestion` (`asset:create`), `accept-risk-suggestion` and `dismiss-risk-suggestion` (`risk:edit`). Each
card calls the existing `/api/risk-assets/suggestions/...` endpoint after the person confirms; a risk can only be accepted
after its asset. A tool that shows only the caller's own data (`list_my_tasks`, `list_my_notifications`,
`list_assigned_questions`, `explain_assigned_question`, and `get_task` for who does not manage tasks) reads
`AssistantCaller.subject`, the token's `sub`.

The analyst is the IT team's role: it holds only `assessment:answer-assigned` and `task:read`, so the tools show it just
its delegated questions (with the catalogue's explanation of each) and its own tasks, never results, the roadmap, risks
or the profile. The assistant does not suggest or save an answer for it: that is a product decision (ADR 0023).

**One turn.** The context is the one a question sends (redacted), the same on every step. Only the tools the caller has
the permission for are offered (at most 64). Each call runs in a read-only transaction (5 s) and comes back as a result
with a status: `ok`, `denied`, `not_found` (nothing), `invalid` (an argument does not fit), `error` (the tool threw) or
`limit`. Its facts are cut (30; label 120, value 300 characters) and redacted. The final draft is checked as any answer,
and may cite `[org:<tool-name>]`.

| Property (`alinha.assistant.agent.`) | Default | |
|---|---|---|
| `enabled` | `false` | off: one draft per question, as before |
| `max-steps` | 4 | model calls; the last one must answer |
| `max-calls-per-step` | 4 | |
| `max-calls-per-turn` | 8 | |
| `deadline` | `100s` | the whole turn |

Not configurable: 48 KiB of facts per turn, and 256 KiB per request (past it the newest results are left out and the
model must answer).

**Fallback.** No tool offered, or an AI Service that answers the first step with 404 or `422 tools_not_supported`
(remembered 5 minutes): the question goes the usual way. Any other failure is the AI being unavailable.

**Audit.** `assistant.message-answered` carries `mode` (`agent`, `text`, `text-fallback`), `steps` and `tools`
(`name:status`), never arguments, results or text. Results are not stored.

**Continuing after a card.** With the loop on, a `write` card the loop proposed may be followed up once, when the person
confirms it: «registar o servidor SRV09 e depois um risco nele» is two cards, and the second is proposed after the first
ran, when the new record exists. The shell reports the card `executed` as before and then calls
`POST /api/assistant/conversations/{id}/actions/{actionId}/continue` (or `.../continue/stream`, the same events) with the
`id` the endpoint returned for the record it created, if it is a UUID. The core builds the turn from its own data: a
sentence naming the card's operation and the record's name (written by the platform, never stored as a message of the
person's, no id in it), the conversation's history, and the record as a known entity, so the next `propose_*` may name it
without a lookup. The model may read and propose again within the usual limits (4 model calls, 8 tools, 100 s) and is
asked for one sentence. Rules: at most one continuation per card (a second request is `409`, as is a card that was not
executed), the id is read only for an operation that declares `produces` in the catalogue and only as that entity
type, a reply that fails the checks is dropped (the card is still spent), and with the loop off, the AI Service without
tools or a consultant in the thread the conversation comes back unchanged. Audited as `assistant.action-continued`
(ids, counts, tool names; no text). The same BFF and Nginx limits as a question apply.

**Never links or images.** Tool results are untrusted data that reaches the model: assistant text must render no link
and load no image.

## Who is asking (role and area)

The assistant speaks to three kinds of person, and the core tells the AI Service which in `context.assistant.role`
(`client`, `technical`, `consultant`) and `context.assistant.area` (`client`, `portfolio`). Both are derived in
`AssistantAudience` from the caller's permissions, which come from the token, never from the question or a request
field: `conversation:review` is the consultant (area `portfolio`), `audit:read` the Designated Officer (`client`), any
other caller the IT team's analyst (`technical`, the narrowest voice). Absent, the AI Service uses the client voice.

The agent prompt (`question.v15`) keeps one text per role (`prompts.agent_system`): the client's is the manager voice of
v7; the analyst's is precise, about their own work, and says it cannot see risks, results, profile or roadmap; the
consultant's is a colleague's, cites the evidence for each statement, drafts the texts they ask for directly in the
answer (labelled AI-generated; nothing is sent) and is never sent to "the consulting team", which they are. Every role
answers "what do I do next" from the tools it may use, with a short prioritised list.

**Context first (`question.v9`, rule J).** When a question depends on how the company works ("como proteger a nossa
infraestrutura?", "o que devo fazer primeiro?") and neither the organization data nor the tools say it, the agent reads
the tools it may use and, if it is still ambiguous, asks ONE short clarifying question before advising. The question is
the whole answer: `answerKind` `conversation`, no citation. It never asks when the data already answers, never asks for
personal data, asks at most one question per turn and does not repeat one the history already answered. The AI Service
sets `conversation` for a one-line single question on this prompt only (`drafts.is_clarifying_question`); `question.v8`
and `/v1/drafts` (v7) are unchanged. Eval: the `clarify` scenarios of `ai-service/eval/agent_scenarios.yaml`. The shell shows a greeting and
suggested questions by the same audience (`frontend/shell/src/assistant/suggestions.ts`).

**Navigation is not confirmed (`question.v13`, rule L).** A card of the `open-page` action opens the page beside the chat by
itself (see "A page beside the chat"), so the model must not ask the person to confirm it: it says in one sentence that the
page is opening beside the chat ("A abrir a página dos Riscos ao lado do chat.") and never "Confirme no cartão" about a
navigation. Every other operation writes data, and still has its confirmation card. `question.v12` stays as published.

**Ephemeral policy draft (`question.v12`, rule K).** The assistant may draft a security policy or procedure (information
security, backups, incident response, access control, ...) as an ordinary chat answer, for every role: the client no
longer gets the "documents are prepared with the consulting team" refusal for these, while any other document (letter,
e-mail, notification to an authority, report, plan, template) is still refused. The draft is Markdown in European
Portuguese with a fixed shape (Objetivo, Âmbito, Responsabilidades, Regras, Revisão), is grounded in what the read tools
and the organization data say (each fact cited by its `[org:...]` section), leaves a visible `«[a completar: ...]»`
placeholder for anything they do not say, says nothing about the law unless a cited excerpt supports it, and ends with one
sentence saying it is a starting draft written by AI that the consultant and legal advice must review. It is
`aiGenerated` and `requiresHumanReview` like every answer, and with no legislation cited it is `answerKind` `guidance` or
`organization`, never an error. Never links or images (above). Asked to save, approve, version, publish or send it, the
assistant says it cannot: the text exists only in the answer.

*Post-MVP boundary.* There is no storage, versioning, approval workflow, file upload, new table, write endpoint or action
card for policies: that is Policy & Evidence (ADR 0008), not built yet. The guided policy draft with a consultant's
approval (RF23, `policy.v1`) is a separate flow. A draft that states a legal obligation without citing an excerpt is
still refused by the usual uncited-claim check, so the prompt asks for no legal statement beyond the cited ones. Eval:
the `policy` scenarios of `ai-service/eval/agent_scenarios.yaml`. No Kotlin change: the answer is longer than a
conversation reply but the final text has no limit of its own (the 2000-character cap is on the text that accompanies tool
calls only), and the history the core resends is cut to 1000 characters per turn.

## Permission

`assistant:ask`, owned by the core (`CorePermissions`), granted to `consultant`, `responsible` and `analyst` — see
`docs/rbac.md`. The analyst is the person answering the questionnaire, and asking what a control means is the point of
the feature; the panel only exposes what the legislation says and what they can already read. The pages render the
panel only for someone who has the permission, and the endpoint answers `403` to anyone who does not.

## When the AI is down

The AI Service unreachable is a `503` (`ASSISTANT_UNAVAILABLE`) with the Portuguese message "O assistente não está
disponível de momento. Tente mais tarde ou fale com a equipa de consultoria." A request the gateway refuses to build (a
limit, a contract mismatch) answers the same `503`: the assistant cannot answer it either. The page keeps working:
the panel shows that message (the host page maps the problem detail with `errorMessage`), the question stays in the
box and can be sent again. There is no answer, so nothing points to the consulting team on this response.

An answer the checks reject (uncited, or citing an unknown source) is not an outage: it is treated as "not covered by
the reference legislation" and answered with the platform's own text, `notAnswered: true` and a pointer to the consulting team in the chat.
The refusal is still recorded (`ai.assistant-rejected`, with the reason, model and prompt version and never the
question): a run of them is a prompt-injection attempt worth seeing. There are no sources, so it carries no
provenance.

## Configuration

There is no e-mail to the consultant in the FR21 legal assistant either: the `alinha.assistant.consultant-email` property and
the response field `consultantEmail` were removed (ADR 0025). A not-answered answer says "Pode falar com a equipa de
consultoria aqui no chat." and the panel offers no mail or copy action.

### A page beside the chat

When a card of the assistant points to a page of the area (a `navigate` card, or "Ver ao lado do chat" on a finished one), the page opens to the right of the conversation by itself, with no confirmation (showing a page changes nothing; only a card that writes still asks), and so does the list of what a confirmed card just created, from fresh data, so the list shows the item exists (only on the full-page assistant: the floating chat keeps a "Ver ao lado" button, so it does not leave the conversation mid-way), as Tally and Vanta show what the assistant talks about. In «Assistente» (full page) the address carries it as `?ver=<page>` (`assets`, `assessment/<id>`; lower case, digits and hyphens only), so it survives a reload and can be shared. In the small floating chat the same card grows the chat into the full-page assistant with the page open. The panel renders the plugin's own route with the host the area already provides (`matchRoutes` + `renderMatches`, no iframe, so the framing headers stay as they are): same page, same permissions, a link inside it changes the panel's page, and "Abrir em página inteira" leaves the chat. The portfolio assistant has no panel yet: its cards go to the page. A `navigate` card on a fresh live reply (never one reloaded from history) goes to its page by itself in every place it is shown (full page, floating chat, portfolio), whether the chat can show it beside itself or not; the card shows no confirm button. Inside the panel the page is compact: `PaneModeContext` (`usePaneMode()` in `@alinha/ui`) makes the shared `PageHeader` render nothing (no title, subtitle, help or actions; the panel's title bar names the page), and `[data-pane]` rules in the shell's `index.css` hide a raw `h1` and make grids, flex rows, tables and fields fit the narrow width without horizontal overflow. The «Assistente» entry is always the first of the sidebar and of the mobile tab bar, for every persona.

## AI proposal of a risk scenario (issue #420)

On a risk of the register, the consultant can ask for "Sugerir cenário com IA": a scenario, a range of the financial impact in
euros and one mitigation with its estimated cost, made from the risk's own data (title, vulnerability, description, its
asset's name, type and criticality, the register's likelihood and impact) and, when the organization plugin gives them
through the plugin-api `OrganizationProfileDescriber`, the organization's sector and size as codes. It is an ephemeral draft
like the assistant's answers (ADR 0011), with its own rules:

- **Endpoint.** `POST /api/risk-assets/risks/{riskId}/scenario-draft`, permission `risk:edit` (consultant), tenant from
  `TenantContext`, no body. The risk is read in a short read transaction, the AI Gateway is called outside any transaction
  (`AiGateway.draftRiskScenario`, task `risk-scenario`, prompt `risk-scenario.v1`), then one `ai.draft.created` audit entry
  records the provenance (model, prompt version, date; never the text, RNF14) in a transaction of its own.
- **Nothing is stored and nothing depends on it.** The Compliance Engine never reads it (RNF05). The answer is labelled
  `aiGenerated`, cites no legislation (`sources` is empty) and says what it was made from (`basedOn`). The amounts are the
  model's estimates in whole euros, never a measured loss.
- **Redaction (RNF13).** The risk's free text travels under `context.untrusted.risk` and is redacted like any client text;
  the profile is codes. The AI Service cannot write platform data (RNF11).
- **Checks.** The AI Service refuses (502 `invalid_draft`) an answer that is not one JSON object with a scenario, a mitigation,
  amounts in 0 to 1 000 000 000 whole euros and a minimum not above the maximum; the core checks it again
  (`AiOutputChecks.checkRiskScenario`): labelled, valid against the contract, no sources, no legal reference in brackets.
- **UI.** In the risk's edit drawer, a panel with the AI label, the proposal, its provenance and the basis, and the buttons
  "Usar estas sugestões" and "Descartar". "Usar" only **fills the form** (description, exposure range, mitigation cost, and the
  mitigation as one more new roadmap action); the person reviews and saves with the ordinary update. The mitigation is only
  saved with the `mitigate` treatment. When the AI is down the page shows the "AI unavailable" notice and the form carries on.
- **Contract.** `contracts/ai/ai-service.v1.yaml` grows only: task `risk-scenario`, `context.untrusted.risk` and
  `organizationProfile`, the `RiskScenario` schema and the optional `AiDraft.riskScenario`; examples valid and invalid in
  `contracts/ai/examples`. The plugin endpoint is in `contracts/openapi/alinha.yaml` (`draftRiskScenario`).
