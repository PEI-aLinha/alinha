# AI assistant: study and proposal (Tally-style agent with consultant handoff)

Status: **proposal**, not decided. Nothing here is implemented. It feeds two ADRs the team has yet to write (handoff,
assistant actions) and the sprint plan. Date of the study: 2026-12-10.

## 1. What the assistant should be

A chat like Tally's: it **knows the organization**, **guides** the person, **prepares drafts**, **performs operations on
their behalf through the platform**, and **brings in the aLinha consultant** when it is not reliable enough or when the
person asks. Today it is a legal Q&A box that cites two Portuguese laws (`docs/ai-assistant.md`).

## 2. How Tally works (public sources only)

Sources: mytally.io home page, ECO interview with the CEO, Tek Notícias (18 Mar 2026), PME Magazine, Público/ECO
launch coverage. **No source documents the agent's internals, confidence thresholds or an automatic escalation rule**:
the "hand over when confidence is low" behaviour is a requirement we set, not something we could confirm Tally does.

| Aspect | What Tally says |
|---|---|
| Model | "A IA prepara, o CC valida": the agent reconciles transactions, categorises expenses and prepares the filings; a certified accountant validates and signs. Human-in-the-loop, accountant stays legally responsible. |
| Actions | Issues and sends invoices, reconciles bank transactions with invoices, suggests an accounting classification per expense, answers questions with the company's context (knows which expenses are deductible, the VAT due). |
| Proactive guidance | When a document is missing the agent contacts the client to get it; the client works from a "pending tasks" flow. Client and accountant "only intervene when strictly necessary". |
| Human handoff | The person can ask at any time: they tell the agent, which brings an accountant **into the same chat**, or books a video call. "One click to get a person" is a top customer comment. Over 700 conversations, ~50% included the accountant, by the client's choice. |
| Review gate | Before each periodic VAT filing the accountant validates the agent's entries and submits. |
| Channels | Web app, **WhatsApp** and e-mail, 24/7. |
| Locale | Agent adapted to local regulation; integrates with the local ERP/accounting software of each country. |
| Price | From 60 EUR/month (60 to 220 EUR). |

What carries over to aLinha: the same split of work. AI prepares, a human validates (CLAUDE.md: "AI drafts, humans
decide"); one-click handoff into the same thread; proactive pending tasks; actions inside the product.

## 3. Problems of the current assistant

Context: the chat gets only a few summary facts per plugin (10 assets, 10 high risks, 8 gaps, 5 action titles); risks
are withheld from the client until the roadmap is validated; the page the person is on is never sent; history is 10
turns of 1000 characters; consultant replies never reach the model.

Knowledge: only DL 125/2025 and Regulamento 756/2026 are indexed (GDPR and AI Act are empty, yet the header, greeting
and prompt claim them); 128-token chunks (median 420 characters) with one chunk per article reference and 8 excerpts
per answer, so long articles are cut; semantic search only (MiniLM), no lexical lookup of "artigo 27.º", no reranking;
11 odd `decreto-lei` references; the evaluation set has 16 questions; exact-match citations turn a shortened reference
into "não tenho essa informação".

Intelligence: any answer without a citation is replaced by the canned text, including greetings, "explain better",
good-practice questions and questions about the platform; the prompt restricts the model to the legislation; documents
are refused; no streaming, no Markdown, sources are bare labels, no feedback or log of unanswered questions.

Handoff: only a `mailto:` button. A consultant sees a conversation only when a reply is held by keyword rules; cannot
write outside the one review message; the client cannot reply to the consultant inside the thread; nobody is notified
when the assistant fails.

## 4. Target design

Constraints that stay (CLAUDE.md): compliance status only from the Compliance Engine; AI Service never writes platform
data and only the AI Gateway calls it; tenant from the token; every endpoint has `@RequiresPermission`; every write
calls `AuditTrail.record` in its transaction; plugins talk through `api/`/`events/` only; no business logic in Python.

### 4.1 Actions: the assistant operates as the person

- The model **proposes** a structured action; it never executes. The AI Service returns `proposedActions` in its
  response (new contract version, `question.v5`; `v1` stays until consumers migrate).
- Each plugin registers `AssistantAction` beans (like `AssistantContextProvider`): id, JSON Schema of the arguments,
  required permission, `kind` (`read`, `navigate`, `prefill`, `write`) and a human description. A new core interface,
  so plugins add actions without the core knowing them.
- The **core** validates the proposal against the registry and the caller's permissions, then:
  - `read`: runs it and gives the result back to the model as untrusted data;
  - `navigate` / `prefill`: sent to the shell, which routes to the page and fills the form with the user's own session
    (the person sees and corrects it; nothing is saved);
  - `write`: shown as a confirmation card; only after the person clicks does the core call the plugin's `api/` with the
    **person's** permissions, tenant and an audit event with `via=assistant`. No silent writes.
- Prompt injection: documents and evidence stay untrusted; an action's arguments are validated by the schema, and a
  `write` always needs the click, so injected text cannot act alone.
- First actions (MVP): open a page, prefill the questionnaire answer, create or update an asset or a risk, assign a
  task, start an assessment. Compliance statuses are never written by the assistant.

### 4.2 Drafts

Policy and notification drafts (RF23) become a stored **draft** attached to the organization, status
`draft -> in_review -> approved`, labelled `aiGenerated` with provenance. The client sees it only after a consultant
approves (RNF12), the existing hold rule, now explicit instead of keyword-based.

### 4.3 Reliability and handoff

Decide with **deterministic signals**, not the model's own confidence (self-reported confidence is poor):
- retrieval: best excerpt score below a threshold, or no excerpt;
- output checks failed or `notAnswered`;
- the question touches a sensitive topic list (sanctions, incident notification deadlines, legal liability, data
  breach);
- the person rephrases the same question twice, or says it did not help;
- a `write` action of high impact;
- the person asks (always one click: "Falar com a equipa de consultoria").

Then: conversation status `handed_off`; domain event `ConversationHandedOff` (notifications plugin alerts the
organization's consultant, `/portfolio` shows an inbox); the consultant **joins the same thread** and both sides can
write; the assistant pauses while a consultant is active and can be handed back; the client sees "A equipa de
consultoria juntou-se à conversa". The consultant sees the full context: history, sources and what the AI had.
Consultant messages enter the history for later AI turns.

### 4.4 Answers

Three kinds, labelled: **legal** (cited, as now); **about your company** (`[org:...]`); **general guidance** (no
citation, labelled "orientação geral, não é aconselhamento legal", never a legal claim). Only the third is new, and the
canned "não tenho essa informação" is kept for legal questions only. Page context (route, control, assessment) is sent
every turn.

### 4.5 Knowledge and context

- Index the missing law (GDPR, AI Act, NIS2 directive) before the header claims it; until then, remove "RGPD · AI Act".
- Chunk by article with the whole article available, hybrid lexical plus semantic search, reranking, an evaluation set
  of 100+ real questions.
- Richer providers: questionnaire answers and evidence status, pending tasks, deadlines, provider findings
  (code-repository, external-surface), validated roadmap with rationale for the consultant only.
- Show risks to the client with a "draft" label instead of withholding them.

### 4.6 UX

Streaming, Markdown, source excerpts with links, thumbs up/down plus an unanswered-questions report, "pending tasks"
proposed proactively by the assistant. WhatsApp and e-mail channels are post-MVP.

## 5. Plan

| Phase | Content | Touches |
|---|---|---|
| 0 quick wins | drop "RGPD · AI Act" claims, send page context, fix the suggestion chips, keep non-legal replies, one-click handoff button | core, shell |
| 1 handoff | statuses, event, consultant inbox, two-way thread, notification (ADR 0018) | core, shell, notifications |
| 2 actions | `AssistantAction` registry, read/navigate/prefill, confirmation card for writes (ADR 0019) | core, shell, plugin-api, all feature plugins |
| 3 drafts | stored drafts with review (RF23) | core, organization |
| 4 knowledge | new laws, chunking, hybrid search, evaluation set | ai-service, frameworks |

Phases 1 and 2 change `plugin-api` or the core's interfaces: follow the coordinated-branch procedure in `CLAUDE.md` and
list the affected plugins first (assessment, organization, risk-assets, notifications, dashboard-reports).

## 6. Open decisions for the team

1. Which model and provider (#146): actions and reliable citations need a stronger model than the local one the
   prompts were tuned on.
2. Who the consultant on duty is, and the response time shown to the client.
3. Which writes the assistant may propose in the MVP, and which stay human-only.
4. Whether handoff is allowed in the SME's out-of-hours (notification only, or also e-mail).
5. Retention of a consultant-joined thread (today 180 days without activity, ADR 0016).

## 7. Alignment with the technical report (RF/RNF/US) and the MVP

Checked against the Relatório Técnico (sections 2.5 scenarios, 2.6 user stories US01–US39, 3.1 RF01–RF39, 3.2
RNF01–RNF21), `README.md` (MVP plugins and sprints), `docs/rbac.md` and ADR 0008/0009/0011/0016/0017.

Verdict: the Tally model fits the report's own principles ("AI drafts, consultant validates", RNF12). The report does
**not** ask for a chat that operates the platform: RF21 is a legal Q&A restricted to the reference legislation, with the
option to ask the consultant. So the actions and the handoff are an **extension** and the report (or an ADR) must say
so. Everything the chat does must keep each role's permissions (RNF08) and the consultant's approval gates (RNF12).

### 7.1 What can be done in the chat, by MVP capability

Legend: **Chat** = the assistant proposes it and the person confirms in a card; **Guide** = the assistant opens the
page and pre-fills, the person does the last click on the page; **No** = never through the chat.

| Capability (RF / US) | Who may (permission) | In the chat |
|---|---|---|
| Register the organization (RF01, US10) | registrant | Guide. The onboarding area has no chat today, and NIF, e-mail and phone must never pass through the model (RNF13). |
| See the applicable frameworks and the NIS2 classification (RF02/03, US11/34) | consultant, responsible (`organization:read`) | Chat (read). |
| Edit the organization profile / register the CNCS qualification (RF02) | `organization:edit` | Chat with confirmation. |
| Invite analysts, assign questions and tasks (RF05/06, US12/14) | responsible (`member:manage`, `task:manage`) | Chat with confirmation; the e-mail address is typed in a form field, not sent to the model. |
| Answer the questionnaire, save progress (RF07/08, US13/28) | responsible (`assessment:answer`), analyst only the assigned ones | Chat prefills and explains each question (RF09, US33); saving needs confirmation. Answers are self-declared: the assistant never sets a control status or level (RNF05). |
| Submit the assessment (US13) | responsible (`assessment:submit`) | Chat with confirmation. |
| See level, gaps, roadmap (RF10/13, US15/16) | after validation only (RF11) | Chat (read), and only what the person may see today (RF11). |
| **Validate results and roadmap** (RF11/14, US02) | consultant (`assessment:review`, `roadmap:edit`) | **No.** Validation is the consultant's explicit human act (RNF12). The chat prepares and opens the page. |
| **Generate the roadmap order with AI** (RF22) | consultant | Chat may start the AI suggestion; accepting each item and validating stay explicit. The client never triggers it. |
| Export the PDF report (RF12, US17) | after validation | Chat opens or downloads. |
| Assets and critical services (RF35, US35) | responsible, analyst (`asset:create`, `asset:edit`); critical services only responsible | Chat with confirmation: the best fit for "create assets". |
| **Create risks** (RF36, US36) | **consultant only** (`risk:edit`) | Chat for the consultant, from assets and the context, saved as draft until the roadmap is validated (`risk:read-draft`). A client asking for it gets the explanation and a handoff, not an action. |
| Dashboards (RF26/27, US08/25) | consultant, responsible (`dashboard:read`); analyst none | Chat summarises and opens (read). |
| Alerts and notifications (RF28) | all (`notification:read`) | Chat (read, mark as read). |
| Connect the code repository (US37) | `code-repository:connect` | **No.** Credentials and OAuth (RNF09); the chat opens the page. |
| Activate the external surface (US37) | responsible (`external-surface:activate`) | **No.** Domain ownership authorization is a human step (ADR 0009). |
| History of changes (RF29, US09) | `audit:read` | Chat (read). |
| Policy drafts, adoption of policies (RF23/24, US03/18/19) | Policy & Evidence, post-MVP | Outside the MVP. The chat keeps answering informatively and holds drafts for review (ADR 0016). |
| Evidence submit, accept, reject (RF15–19, US04/20/21/29/30) | Policy & Evidence / Review & Approval, post-MVP | Outside the MVP (ADR 0008). Read-only answers about evidence status only. |
| Incidents and legal deadlines (RF25, RF30–34, US05–07/22–24/31) | Incident Reporting, post-MVP | Outside the MVP; report scenario 5 depends on it. |

So of the MVP, about a dozen operations fit the chat (read, prefill, create or edit with confirmation) and three are
deliberately kept human: validation, connecting external systems, and authorizing a domain.

### 7.2 Conflicts and gaps with the report that need a decision

1. **RF21 says "apenas na legislação de referência".** The "general guidance" answer type in 4.4 breaks it. Either
   amend RF21 to allow labelled general guidance, or drop 4.4 and keep the not-answered text for everything uncited.
2. **RNF12 / RF11 / RF14.** Nothing AI-generated reaches the client without the consultant's registered approval. The
   chat must therefore never validate, publish or accept on behalf of a person, and a confirmation card is not an
   approval. Only the consultant validates, and on the existing page.
3. **RNF13 (personal data never reaches the LLM).** Operations that take a NIF, an e-mail or a phone number must take
   it in the form field, never through the model. The model sees field names and non-personal values only. Today the
   organization name already goes out as a fact (`OrganizationAssistantContext`), against the chat's own "do not write
   personal data" hint: decide and align.
4. **RNF08 / US27.** The analyst sees only the assigned tasks "sem qualquer outra informação da organização": the
   context providers and the actions must be filtered by the caller's permissions (the providers already check them,
   the new actions must too). The consultant's chat across clients needs the same tenant discipline (RNF03, ADR 0002).
5. **RNF04.** Every write the assistant performs is audited in its transaction, actor = the person, `via=assistant`.
6. **RNF05.** The assistant can propose answers and risks, but statuses and levels only come from the Compliance
   Engine. A status in a reply must come from the stored result, never from the model.
7. **RNF17.** The action registry must be a core interface that plugins implement with a bean, like
   `AssistantContextProvider`, so adding an action changes no core code. It still changes `plugin-api` or the core
   interfaces: coordinated branches (see 5) and the five MVP feature plugins.
8. **RNF12 / AI Act.** Keep the "you are talking to an AI" notice in the chat and the AI label on every reply and on
   every action card.
9. **RNF15 / ADR 0016.** A thread the consultant joins holds personal data of two people: confirm the 180-day
   retention and the 1-year audit rule still hold.
10. **Report coverage.** Scenarios 3 (policy), 4 (evidence) and 5 (incident) rest on post-MVP plugins, so the demo
    cannot show them through the chat. The report's RF21 also does not mention the handoff in the thread: add RF21b.

### 7.3 Schedule risk

The MVP ends before 20 December (sprint 3: 9–15 Dec, stabilisation 16–22 Dec). The full agent (registry, confirmation
cards, handoff, drafts) is more than the time left. A thin slice that keeps the promise of the demo, and respects the
report:

1. handoff in the same thread and the consultant inbox (answers the report's "pedir esclarecimento ao consultor");
2. page context and the richer providers;
3. five actions: open a page, create an asset, create a risk (consultant), fill a questionnaire answer, assign a task;
4. everything else after the MVP.
