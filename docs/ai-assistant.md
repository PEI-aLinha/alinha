# Legal assistant (RF21)

The panel "Perguntar ao assistente" answers a free-form legal question in plain European Portuguese, using **only**
the platform's reference legislation, marks the answer as AI-generated and lists the excerpts it used. When the
legislation does not cover the question, it says so and offers to ask the consultant.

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
6. `AiOutputChecks` refuses an answer whose `notAnswered` is `true` with sources or with a blank text, and only
   accepts the not-answered outcome on the question path: a roadmap draft with no sources is still a failure.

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
guarantee them, so a near miss surfaces as "não tenho essa informação" with the consultant action rather than as a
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
(`GET`/`POST`, `PATCH`/`DELETE /{id}`, `POST /{id}/messages`, `POST /{id}/review`), with `conversation:read` and
`conversation:write` (consultant, responsible, analyst) and `conversation:review` (consultant). The tables are
`core.assistant_conversation` and `core.assistant_message`; conversations without activity for
`alinha.assistant.retention` (180 days) are deleted at `alinha.assistant.retention-cron`. A reply to a request for a
draft is held for review: the client gets a notice instead, another consultant (never the owner) may edit and approve
it, and the core publishes `ConversationSubmittedForReview` / `ConversationReviewed`. What is held is decided in layers
(ADR 0016): every reply of a policy draft; `ReviewRule` on requests to write a document and the question after one,
and on replies shaped like a document (headings, letter lines, blanks to fill in) whatever was asked; and
`question.v4` refuses to write documents in a question conversation. A refused answer is audited as
`ai.assistant-rejected`, like the page assistant's. The question and its reply are stored
together after the AI answers: when the AI is unavailable nothing is stored. The audit trail never holds the text.

## The organization's own data (ADR 0017)
The chat's question also carries what the plugins know about the organization: each `AssistantContextProvider`
(organization profile, assets, risks, assessment) returns a few facts when the caller may read that data. They go
under `context.untrusted.organization`, capped and redacted like the rest. Prompt `question.v4` (v3 plus a worked example) cites them as
`[org:<id>]`; the gateway accepts only sections it sent, and the chat lists them under «Fontes» as «Dados da
organização: <label>», apart from the legislation. Compliance status still comes only from the Compliance Engine.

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
box and can be sent again. There is no answer, so there is no "ask the consultant" action on this response — that
action belongs to a not-answered answer, or to the person's own message to their consultant.

An answer the checks reject (uncited, or citing an unknown source) is not an outage: it is treated as "not covered by
the reference legislation" and answered with the platform's own text, `notAnswered: true` and the consultant action.
The refusal is still recorded (`ai.assistant-rejected`, with the reason, model and prompt version and never the
question): a run of them is a prompt-injection attempt worth seeing. There are no sources, so it carries no
provenance.

## Configuration

`alinha.assistant.consultant-email` (from `secret/alinha/app`, optional) is the fallback address behind "Perguntar à
equipa de consultoria". The tenant's own consultant comes first, read through `ConsultantContacts` (#275): the team
behind the button is different for each organization. The property covers an organization that has none assigned yet,
and an identity provider that cannot be read. The panel opens a `mailto:` with the question that was answered in the
body; without an address the action copies that question and tells the person to send it to the consultancy team. It
is runtime configuration, not a build-time `VITE_*` value.
