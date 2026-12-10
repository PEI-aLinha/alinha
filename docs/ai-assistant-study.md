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
