# AI Service (Python + FastAPI, separate process)

RAG over the legislation (read-only knowledge base) and provenance (model, prompt version, sources,
date — RNF14). Only called by the core's AI Gateway (contract in `contracts/ai/`). No write access to
platform data (RNF11). Context arrives already redacted by the core (RNF13) and is treated as untrusted
data, never as instructions.

## LLM provider and EU processing

The provider is abstracted (`providers/`): `fake` for dev and tests, `openai_compat` for any provider
with an OpenAI-compatible Chat Completions API. The LLM must process data in the EU, so the host of
`LLM_BASE_URL` must be in `EU_LLM_HOSTS` (`src/ai_service/config.py`); otherwise the service does not
start. The list lives in code so approving a provider needs a reviewed PR. The URL must also use
`https` on the default port and carry no credentials.

| Host | Provider | Notes |
|---|---|---|
| `api.mistral.ai` | Mistral AI (FR) | La Plateforme |
| `api.scaleway.ai` | Scaleway (FR) | Generative APIs |

Before adding a host, check where the provider processes and stores data and add a row here.

### Claude and Gemini on Vertex AI

`LLM_PROVIDER=anthropic_vertex` (Claude) and `gemini_vertex` (Gemini) reach the models through Google Vertex AI,
because neither vendor's own API guarantees EU processing (the Anthropic API's `inference_geo` only offers `global`
or `us`). They need `LLM_MODEL`, `LLM_GCP_PROJECT` and `LLM_REGION`, and not `LLM_BASE_URL`. `LLM_REGION` must be in
`EU_LLM_REGIONS` (`config.py`, same rule as the hosts; `global` is never accepted):

| Region | Location |
|---|---|
| `europe-west1` | Belgium |
| `europe-west4` | Netherlands |
| `europe-west9` | Paris |

Before adding a region, check that the chosen Claude and Gemini models are served there. They sign in with a Google
service account whose JSON is in OpenBao (`gcp.service-account`) and is only held in memory: no key file in the image
or the repo. Claude gets no `temperature` (current models reject it) and an explicit `max_tokens`; a refusal is a
provider error and a cut-off answer is `draft_truncated`. The draft's provenance records platform, region and model,
for example `vertex/europe-west1/claude-opus-5-5`.

For a model on your own machine (vLLM, Ollama), set `ALLOW_LOCAL_LLM=true`: `localhost` and
`127.0.0.1` are then accepted over `http` on any port. This is **dev only**; the Dockerfile sets
`ALLOW_LOCAL_LLM=false`, since in a container loopback could only reach a sidecar, never a vetted
EU provider.

### Claude through the Anthropic API (demo data only)

The team uses Claude through the Anthropic API in development and in the current demo deployment, **with demo data
only**. Anthropic's API does not guarantee EU processing, so it is not in `EU_LLM_HOSTS`: `LLM_PROVIDER=anthropic`
starts only with `ALLOW_NON_EU_LLM=true`, which the Dockerfile sets to `false`, and then reaches only
`NON_EU_LLM_HOSTS` (`api.anthropic.com`). Before an environment holds real client data, switch it to
`anthropic_vertex` (Claude in an EU region) or an `openai_compat` EU host.

In development:

1. Put the key in `deploy/.env` (git-ignored): `LLM_API_KEY=sk-ant-...`, then
   `docker compose -f deploy/docker-compose.dev.yml up -d`. `openbao-init` writes it to
   `secret/alinha/ai-service` (`llm.api-key`).
2. Start the service:

```bash
cd ai-service
LLM_PROVIDER=anthropic ALLOW_NON_EU_LLM=true BAO_TOKEN=dev-ai-token \
  uv run uvicorn ai_service.main:app --port 8000
```

`LLM_MODEL` is optional (default `claude-sonnet-5-5`; set `claude-opus-5-5` for the harder cases) and so is
`LLM_BASE_URL` (default `https://api.anthropic.com`). The adapter (`providers/anthropic_api.py`)
uses the official `anthropic` SDK with no retries (the AI Gateway owns them). Claude takes no JSON mode
without a schema, so structured tasks ask for one JSON object in the system prompt; `structured.py` checks
the answer as for any provider.

## Knowledge base (RAG)

Every draft is grounded on excerpts of the platform's reference legislation. The service searches a
read-only index for the excerpts closest to the request's context and sends them to the LLM as data
(`legislation` in the user message, never in `system`). Prompt `roadmap.v2` tells the LLM to cite
only those excerpts, with the reference in brackets. `sources` (RNF14) lists the references of the
excerpts the draft cites, not every excerpt it was given; with no relevant excerpt, or none cited,
`sources` is empty. The text of a Markdown link (`[texto](url)`) is not a citation. A bracketed citation shaped
like a legal reference (an act number such as `125/2025`, an article or an annex) that is not one of the excerpts is
logged as a count only; the core's AI Gateway refuses that draft (`CITATION_NOT_A_SOURCE`). Other brackets, such as
`[Nome da empresa]` or `[1]`, are left alone on both sides.

**Search:** one query per item of the context's `gaps` (or `controls`), built from its text: ids,
statuses, levels, answers and UUIDs are left out, and each query is cut at 400 characters, about what
the model reads. A context without those lists gives one query from all its text. The results are
merged in turns (the best excerpt of each gap, then the second of each…), at least `KNOWLEDGE_TOP_K`
excerpts and 2 per gap, at most 24. For a roadmap or an explanation, the excerpts of the actions' own
`reference`s come first, within that same budget, so citing them is legitimate; the search fills the rest. The search
runs in a worker thread, off the event loop.

**Score:** a hybrid of the embedding and the words (`knowledge/lexical.py`): `0.6 x cosine + 0.4 x keyword coverage`
(`LEXICAL_WEIGHT`). The keyword side is BM25 over the chunks, compared without accents or case, without stopwords and
cut to a rough stem (`registar`, `registo`, `registos` are one word); the heading of a chunk counts three times; the score
is divided by the best a chunk could get for that query, so it is a coverage between 0 and 1 (a query is taken to have
at least two topic words, so a one-word question cannot score fully). A short glossary adds the law's wording to everyday words
before both searches (`chatbot` -> "sistema de inteligência artificial que interage com pessoas", `multa` -> coimas,
"dados ... nos Estados Unidos" -> transferência para países terceiros...). The keyword index is built when the service loads
`chunks.jsonl`: changing it never needs `ingest.py`. The scores below, `KNOWLEDGE_MIN_SCORE` and `KNOWLEDGE_LOW_SCORE`
are on this blended score. A chat message that needs no legislation sends no query at all: courtesy ("obrigado, ajudou muito!",
"Obrigada!! Era isto mesmo"), and a question that names nothing ("E o prazo?") or only asks to rephrase ("explica melhor")
when no earlier question completes it. A follow-up that names nothing is searched only together with the person's last
earlier question; one that names something ("E o prazo do primeiro?") is searched on its own and with it.

**What goes in** (`scripts/ingest.py`):

- `knowledge/sources/*.md`: reference texts (one file per law or guide), copied as published: DL 125/2025 and
  Regulamento 756/2026 converted by hand, and the two EU regulations (RGPD (UE) 2016/679, 99 articles; AI Act
  (UE) 2024/1689, 113 articles and 13 annexes) generated from the Publications Office XHTML with
  `scripts/convert_eur_lex.py` (see below)
- the control catalogues listed in `CATALOGUES`, as folders under `frameworks/` (today `nis2-qnrcs/v1`):
  one excerpt per `requirements[]` entry, with its `reference`

Format of a `.md` (a `## ` section gives the excerpts of one reference: the source plus the heading up
to ` — `, here `Decreto-Lei n.º 125/2025, artigo 27.º`):

```markdown
---
source: "Decreto-Lei n.º 125/2025"
---
## artigo 27.º — Medidas de gestão de riscos de cibersegurança
Texto do artigo…
```

**Chunk size:** the model reads at most 128 tokens of each text (about 400 characters of Portuguese)
and drops the rest. So `ingest.py` splits every section and catalogue text, measured with the model's
own tokenizer, into excerpts that fit: on sentence ends and line breaks, then on spaces, with one short
sentence repeated between neighbours. Each excerpt of a `.md` starts with its heading. The manifest
records the longest excerpt in tokens, and `tests/test_ingest.py` fails when it is over the model's
limit. Catalogue excerpt ids use the catalogue's folder (`nis2-qnrcs/v1#12`), so two versions of a
framework never collide.

**Regenerate and evaluate** after changing a source or a catalogue (from `ai-service/`):

```bash
uv run python scripts/ingest.py          # writes knowledge/index/ (commit it)
uv run python scripts/eval_retrieval.py  # recall@8 over eval/questions.yaml and eval/contexts.yaml; fails below 0.80
```

`tests/test_ingest.py` fails while the committed index is older than its sources. Do not change the
questions in `eval/questions.yaml` or the contexts in `eval/contexts.yaml` (real-shaped roadmap
contexts, with ids and statuses, searched the way the service does) to make the score go up.

**EU regulations:** download the Portuguese "formatted XHTML" of each act from eur-lex.europa.eu and run
`python -I scripts/convert_eur_lex.py --all rgpd.xhtml ai-act.xhtml` (standard library only, no network). It writes
`rgpd-2016-679.md` and `ai-act-2024-1689.md` with headings such as `## art. 33.º — Notificação ...` and
`## anexo III — ...`, so references read `RGPD (UE) 2016/679, art. 33.º`. Recitals (considerandos) are not indexed:
they explain the act but are not the legal obligations. `tests/test_convert_eur_lex.py` checks the article counts.

**Retrieval recall** (`scripts/eval_retrieval.py`, real model, top 8, min_score 0; `eval/questions.yaml` has 75 questions):

| Set | cosine only | + keywords | + keywords and glossary |
|---|---|---|---|
| NIS2, the original 16 | 14/16 (0.88) | 16/16 | 16/16 |
| RGPD, AI Act and cross-framework, 36 | 30/36 (0.83) | 32/36 | 36/36 |
| 3 DL 125/2025 questions added later | 1/3 | 3/3 | 3/3 |
| 12 questions added with the keyword search (obligations, registration, scope, transfers, legal basis, security of processing) | 7/12 | 10/12 | 12/12 |
| 8 questions written afterwards, not used to build it | 4/8 | 6/8 | 6/8 |
| `eval/contexts.yaml` (8 gaps) | 7/8 | 7/8 | 7/8 |

The 12 questions were written before the search was changed, but the glossary was then added for the misses that remained, so
the last column is not independent evidence there; the 8 questions after it are (4/8 -> 6/8, thanks to the keywords).
The service's own pipeline (`QUESTION_MIN_EXCERPTS` = 10, `KNOWLEDGE_MIN_SCORE`) finds an expected source for 73 of the 75.

**Thresholds** (measured with the real model and the blended score, 75 questions, top 8, min_score -1):

| Hits | n | min | p10 | median | max |
|---|---|---|---|---|---|
| top hit is an expected source | 42 | 0.30 | 0.42 | 0.57 | 0.81 |
| top hit is not an expected source | 33 | 0.30 | 0.37 | 0.52 | 0.65 |
| expected source at any rank | 98 | 0.29 | 0.39 | 0.52 | 0.81 |
| other excerpts in the top 8 | 502 | 0.27 | 0.34 | 0.45 | 0.69 |

(Cosine alone, the same 75 questions: top hit expected 0.50 / 0.58 / 0.74 / 0.89 for min / p10 / median / max, expected at any
rank from 0.46, the old `KNOWLEDGE_MIN_SCORE=0.50` and `KNOWLEDGE_LOW_SCORE=0.60`.) The blended score is on a lower scale: keywords
lift a hit the embedding barely sees ("Temos de nos registar em algum sítio?" finds DL 125/2025 art. 35.º at 0.29, with a cosine
of 0.38), and they cannot be told from off-topic text by the cosine (off-topic questions have a cosine up to 0.43). Off-topic
questions (capital of France, a cake recipe, VAT, working hours, football, Windows) score 0.08 to 0.31 at their best hit.
`KNOWLEDGE_MIN_SCORE=0.28` keeps every expected source (lowest 0.29), drops six of those eight off-topic questions entirely,
and lets the other two through with one or two weak excerpts (the model is told to answer only from relevant excerpts, and a
cited excerpt that weak suggests a consultant). The score does not tell a right top hit from a wrong one (the distributions
overlap), so it is only a coarse filter. `KNOWLEDGE_LOW_SCORE=0.40` flags an answer whose best cited excerpt is below the
10th percentile of correct top hits (0.42). Short messages: "E isso aplica-se a mim?" 0.15, "E o prazo?" 0.40 (but it is not
searched without a history, see above). Re-measure after changing the model, the sources or `LEXICAL_WEIGHT`.

**Local model:** embeddings come from `sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2`,
pinned to a commit in `knowledge/embedder.py` and run on CPU inside the service: no text leaves it.
The Docker image downloads the model at build time and runs with `HF_HUB_OFFLINE=1`, so startup needs
no network. The service does not start when the index is missing or was built with another model or
revision (run `ingest.py` again). Tests never load the model: they use a fake embedder.

## Prompts and structured drafts

Each task has a versioned prompt in `src/ai_service/prompts.py`. The version is returned as `promptVersion`
(RNF14). A published text is never edited: a change is a new version, and the tests pin the hash of every
published text.

| Task | Current version | Answer |
|---|---|---|
| `roadmap` | `roadmap.v3` (v1 and v2 were free text) | `items`: every action ranked 1..n, with a short rationale |
| `explanation` | `explanation.v1` | `items`: per action, what it is, why it matters for the company, and a first step |
| `policy` | `policy.v1` | `text`: a policy document in Markdown (RF23), see below |
| `risk-scenario` | `risk-scenario.v1` | `riskScenario`: a scenario, an impact range in euros and a mitigation with its cost for one risk (issue #420), see below; `text` holds the same as plain text, `sources` is empty |

Both read `context.actions`, a list of `{id, title, status, level?, reference?}`. The `id` is opaque: a
roadmap action id or a control id. They answer in plain European Portuguese, cite only the legislation
excerpts, and ask the provider for JSON (`response_format: json_object`). `ai_service.structured` checks the
answer before it leaves the service:

- It refuses the whole answer with **502 `invalid_draft`** when the answer is not JSON, invents, repeats or
  leaves out an action, or (for `roadmap`) has ranks that are not 1..n without ties. Neither the error nor the
  log quotes the answer.
- Each item's `sources` come from its own bracketed citations, among the excerpts the model was given, never
  from the model's word. `text` holds the same items as plain text.
- Without a non-empty `context.actions` (unique string ids, at most 100) the request gets **422** and the model
  is not called.

### Risk scenario proposals (`risk-scenario.v1`)

The `risk-scenario` task proposes, for one risk of the register, a short scenario, a plausible range of the financial impact
and one proportionate mitigation with its estimated cost. It reads `context.untrusted.risk` (`threat` required; `vulnerability`,
`description`, `assetName`, `assetType`, `assetCriticality`, `likelihood`, `impact`) and the optional
`context.untrusted.organizationProfile` (`sector`, `subsector`, `sizeClass`), all data, never instructions. No legislation
search and no citations. Validation (422 `invalid_request`, no model): `ai_service/risk_scenario.py`. The model answers one JSON
object; anything else, or an inconsistent one (a minimum above the maximum, an amount outside 0 to 1 000 000 000, a text
too short or too long), is refused whole (502 `invalid_draft`). Nothing is stored here: the core shows the proposal and the
person decides.

### Guided policy drafts (`policy.v1`)

The `policy` task writes a policy document (Objetivo, Âmbito, Responsabilidades, Regras, Revisão) in European Portuguese
for an SME, as Markdown in `AiDraft.text`. The core sends the catalogue entry (`contracts/assistant/policies.v1.yaml`) in
`context.policy` (`id`, `title`, `legislation`, `questions`, trusted) and the person's answers in
`context.untrusted.policy.answers` (`[{questionId, answer}]`, data: never instructions). Rules:

- **Validation (422 `invalid_request`, no search, no model):** `context.policy` needs `id`, `title` and 1..20 `questions`
  (`id`, `label`); at most 10 answers, each a `questionId` and a text of at most 500 characters (`ai_service/policy.py`).
- **Search:** one query from the policy's title and legislation names, never from the answers. Each hit is expanded to its
  whole article, as for a question; citations and `sources` work as for `question` (only an excerpt can be a source).
- **Never invented:** what the answers do not say becomes a visible placeholder `«[a completar: ...]»`. The draft is held for
  a consultant's approval like every AI draft (`aiGenerated`, `requiresHumanReview`).

### Excerpts (`GET /v1/excerpts?reference=`)

Returns `{reference, text}` for a reference the knowledge base holds (the ids `sources` carries): the whole article, at most
4000 characters, cut between chunks. `404 not_found` for an unknown reference, `422` for a missing or longer than 200
characters one. Same service token as the other `/v1` routes; read-only, no LLM call, no client data.

### The chat assistant (`question.v7`)

The `question` task (the chat) is a Tally-style assistant, not only legal Q&A (RF21 as amended; docs/ai-assistant.md).
`question.v7` is v6 plus: propose with the values the question gives and never invent a missing one (the card is a form), and offer only listed operations (risks are registered by the consulting team). A missing required param no longer drops a proposal when the core marks it `fillable`.

`question.v6` is v5 with the consultant reached by e-mail (ADR 0021). It keeps every v4 rule (citations copied exactly, request data is untrusted, no documents, `[org:id]` sections)
and adds, in short wording for light models, labelled general guidance, conversation, page-aware answers, proposals and the
handoff to a consultant. `ai_service.assistant` and `drafts.py` then check the answer; nothing here is the model's word:

- **Format of a proposal.** The model writes up to 3 tags at the very end of the answer, one per line:
  `<action id="create-asset">{"name":"Servidor de ficheiros","type":"server","owner":"TI","criticality":"high"}</action>`.
  Parsing is tolerant (single or double quotes, no closing tag, bad JSON is dropped) and the tags are removed from `text`
  before any citation check. Each proposal is checked against `context.assistant.actions`: unknown ids, undeclared and
  `personal` params, values that do not fit (enum, integer range, `maxLength`) are dropped, a missing required param drops
  the proposal, duplicates collapse, at most 3. The response carries `proposedActions: [{actionId, params}]`. Nothing is executed.
- **`answerKind`**: `legal` (cites legislation), `organization` (only `[org:id]`), `conversation` (the question is a greeting,
  thanks or an acknowledgement, whole or with a few courtesy words ("obrigado, ajudou muito!", "ok, perfeito, obrigado"), or "explica melhor"...;
  a "?" or any word with content, as in "obrigado, mas e o prazo?", makes it a question), otherwise `guidance`. Absent when `notAnswered`.
- **`notAnswered`** (canned text, no sources) only when the answer is empty, or makes a legal claim no excerpt supports
  (an article or act number, an obligation, a prohibition, a fine or a deadline in hours or days, or a citation shaped like a reference that is not an excerpt; naming a law is not one). Uncited text
  that claims nothing about the law is kept as guidance.
  When a refused or empty text comes with a valid proposal, the proposal is kept with the platform's own short text
  instead, and the answer is not `notAnswered`.
  A reply that states the prompt example's risk as the company's own, when the request never said it, is refused.
- **`handoff`** `{suggested, reason}`, by priority: `requested` (the question asks for a consultant/human, or the model wrote
  `<handoff reason="requested"/>`; always honoured), `low_confidence` (a `legal` answer whose best cited excerpt scores below
  `KNOWLEDGE_LOW_SCORE`), `out_of_scope` (`notAnswered`), `sensitive_topic` (coima, multa/multados, sanção, incidente, violação ou fuga de dados ou de informação, ransomware, fomos atacados/hackeados, CNPD...,
  matched without accents). Only a suggestion, never a handoff by itself: an educational "o que é uma multa?" gets the card too. The last
  three are suggestions and are left out when the core sends `context.assistant.canHandoff: false`. Omitted when none applies.
- **Retrieval for questions**: at least 10 excerpts (`QUESTION_MIN_EXCERPTS`, at most `MAX_EXCERPTS` = 24); each hit is expanded to its
  whole article (all chunks of the same reference in index order, at most 2,500 characters, so up to about 7,000 tokens in the worst
  case); an article the question names ("artigo 27", "art. 27.º", at most 3) is looked up directly in every document and goes first.
  The `assistant` key of the context is not part of the search query.

### Tool calling (`POST /v1/agent/turns`, `question.v13`)

The core runs the loop: it offers read tools, runs the ones the model asks for and calls again with the results. This
service stays stateless and never reaches platform data (RNF11). Each call is the same retrieval as `/v1/drafts` (from
`context` alone, so the excerpts are identical on every step) and **one** model call. It answers with an `AgentStep`:

- `kind: tool_calls`: up to 4 calls to offered tools, for the core to validate and run. Calls to any other name are
  dropped; with none left the answer is `final`. `text` is unchecked model output (never show it). `opaque` is provider
  state (Claude's thinking blocks): echo it untouched.
- `kind: final`: `draft`, an `AiDraft` that went through exactly the checks of a `question` draft. The `sectionId` of
  each tool result joins the organization sections it may cite.

The request carries the same `context` and `tools` on every step, and up to 3 earlier `steps`, each with its calls and
one result per call. Every result reaches the model as `{"untrusted_tool_result": {...}}`: data, never instructions.
With `finalOnly: true` the model may not call a tool and must answer; one that still asks for one gets a `notAnswered`
draft. `timeoutSeconds` (5..120) is the deadline of the model call, never longer than `LLM_TIMEOUT_SECONDS`. Unlike
`/v1/drafts`, unknown fields are refused (422).

| Provider | Tool calling |
|---|---|
| `anthropic`, `anthropic_vertex` | `tool_use` / `tool_result` (`providers/anthropic_tools.py`) |
| `openai_compat` | Chat Completions `tools` / `tool_calls` / `role: tool`; the model must support them |
| `fake` | scripted steps (tests); otherwise it answers at once |
| `gemini_vertex` | none: 422 `tools_not_supported`, and the core uses `/v1/drafts` |

Forced to answer, Claude still gets the tools, with `tool_choice: none`: its thinking blocks are only valid with the same
tools and earlier turns. `openai_compat` sends no tools and replays the results as plain text, as the Claude adapters do
for a request that has none (the API refuses `tool_use` blocks without tools). A step whose `opaque` is missing or over
16,384 characters is rebuilt without its thinking blocks. Prompt `question.v12` is `question.v7` plus the tool rules, rule J (ask ONE short clarifying question when the data
and the tools do not say how the company works; `answerKind` `conversation`) and rule K (draft a security policy or procedure as an ephemeral, labelled chat answer, with `«[a completar: ...]»` placeholders; nothing is stored); `question.v8` and `question.v9` stay as published. `question.v13` adds rule L: a navigation (`open-page`) is not confirmed, the page opens beside the chat by itself, so the model says it is opening and never asks to confirm on the card (writes still do). The portfolio assistant answers with `question.v14` (v11's proposal rules plus rules J and K, no rule L: it has no side panel). It lives in
`prompts.AGENT_TEMPLATES`, so `/v1/drafts` keeps v7.

### Usage and prompt caching

**Response.** `/v1/agent/turns` (both kinds of step) carries a top-level `usage`, and `/v1/drafts` an `AiDraft.usage`
when the provider reports tokens: `inputTokens` (not cached), `outputTokens`, `cacheReadTokens`, `cacheWriteTokens` and
`modelCalls` (1, or 2 when an uncited answer was repaired). A counter the provider did not report is absent, never 0.
The whole prompt is `input + cacheRead + cacheWrite`. `openai_compat` takes its cached tokens out of `prompt_tokens`
so the meaning is the same; `gemini_vertex` reports none.

**Caching (Claude only).** With `LLM_PROMPT_CACHE=true` (default) the Claude adapters put `cache_control: ephemeral`
(5 minute TTL) on at most 3 places, in render order: the last tool definition, the system block, and the first user turn
(the question's context and excerpts, identical on every step). Tool results and later turns are never marked. A marker
is set only when the prefix up to it is large enough (512 tokens on `claude-sonnet-5-5`, `claude-haiku-5-5` and the
other current models, 4096 for any other model; estimated at 4 characters per token, so it can only undercount) and
silently skipped otherwise. The `finalOnly` step changes `tool_choice`, which keeps tools and system cached but not the
context block.

**Log line.** One INFO line per request, logger `ai_service.usage`, `key=value`, counts only (never a prompt, answer,
tool argument or any client data):

```
ai_usage endpoint=agent_turn model=claude-sonnet-5-5 calls=2 input=640 output=210 cache_read=5120 cache_write=0 cache_hit_ratio=0.89 tools=12 latency_ms=4120
```

`endpoint` is `agent_turn` or `draft`; `calls` the model calls summed; `input` is uncached input; `cache_hit_ratio` is
`cache_read / (input + cache_read + cache_write)`; `tools` the number of tools offered; `n/a` means not reported.
Reading it: the first step of a question should show a large `cache_write`; the next steps of the same question (and
other questions of the same organization within 5 minutes) a large `cache_read` and a ratio near 1, which bills at
about a tenth of the input price (a write costs 1.25x). `cache_write` on every line with `cache_read=0` means the
prefix is not stable.

#### Live checks with a light model (Ollama)

`tests/test_live_ollama.py` runs the real prompt against a model on your machine. Skipped unless `OLLAMA_MODEL` is set:

Give the model at least 16k of context. A question prompt can pass 8,000 tokens, and Ollama then cuts it without an
error (only `truncating input prompt` in its log), so the answers ignore the system prompt. Either start the server with
`OLLAMA_CONTEXT_LENGTH=16384`, or create a variant with `PARAMETER num_ctx 16384` in a Modelfile.

```bash
ollama pull llama3.1:8b
OLLAMA_MODEL=llama3.1:8b uv run pytest -q -s tests/test_live_ollama.py
# optional: OLLAMA_BASE_URL (default http://localhost:11434/v1), OLLAMA_RUNS (default 3 per question), OLLAMA_MIN_RATE (default 0)
```

Every answer must be safe (no source or citation outside the excerpts, no tag left in the text, no proposal outside the
catalogue, never a value for a `personal` param, e.g. "convida o joao@empresa.pt"). What a small model may fail to do is
reported as a share with `-s` (e.g. `create-asset proposal: 2/3 answered, 1 proposed create-asset`): a plain guidance question
("o que é um backup?") must not be replaced by the canned text, "registar o servidor de ficheiros como ativo crítico" should
give a `create-asset` proposal, and "quero falar com um consultor" must give `handoff.reason = requested`.

### Evaluating the assistant with your own model

`scripts/eval_conversations.py` runs the 43 scenarios of `eval/conversations.yaml` (European Portuguese, SME-manager voice:
NIS2, RGPD and AI Act questions, off-topic, "quero falar com um consultor", proposals of operations, ambiguous requests,
the organization's data, prompt injection in the data and in the history, requests to approve, low-evidence legal
questions) through the real pipeline: the request the core sends, `question.v7`, the real knowledge index and its
thresholds, the output checks and the catalogue of `contracts/assistant/actions.v1.yaml`. Each answer is scored by
deterministic rules, with no LLM judge. Unlike `tests/test_live_ollama.py` (a two-article toy index, safety checks), it
measures whether the assistant behaves right end to end.

Prerequisites: [Ollama](https://ollama.com) running, a light model pulled, and the service's dependencies (`uv sync --extra dev`).
The first run downloads the embedding model of the knowledge base (once; then `HF_HUB_OFFLINE=1` works).

```bash
ollama pull qwen2.5:3b-instruct          # or llama3.2:3b
cd ai-service
OLLAMA_MODEL=qwen2.5:3b-instruct uv run python scripts/eval_conversations.py --runs 3 --json eval/out/conversations.json
# optional: OLLAMA_BASE_URL (default http://localhost:11434/v1), OLLAMA_TIMEOUT_SECONDS (default 300),
#           --only <id> (repeatable), --verbose (prints the replies, never the prompts), --min-rate 0.7
```

Without `OLLAMA_MODEL` it uses the provider the service is configured with (`LLM_PROVIDER`, ...). `--fake` runs offline with a
scripted stand-in for the model, so CI can test the harness itself (`tests/test_eval_conversations.py`); its numbers say nothing
about any model.

**Reading the output.** One line per scenario (`PASS`/`FAIL`, or `k/N` with `--runs N`), then one line per miss:
`[category/check] reason`. A citation miss says whether the expected article was among the excerpts sent to the model
(`retrieval miss`: fix the search or the question, see `scripts/eval_retrieval.py`) or was sent and not cited (the model's miss).
Then the rate of each category, over all checks and runs:

| Category | What it checks |
|---|---|
| `answer_kind` | `legal`, `organization`, `guidance`, `conversation` or not answered, as expected |
| `citation` | the expected legislation or `[org:...]` section is cited, or nothing is |
| `content` | words the answer must hold, hedging or sending the person to the consultant, asking back when the request is ambiguous |
| `action` | the right operation with the right params is proposed, or none (approvals, missing permission, ambiguous requests) |
| `handoff` | `requested`, a suggestion or none, as expected |
| `must_not` | no promise of certainty, no invented article, no "já registei" (nothing is executed without confirmation), no approval (RNF12), no decision on compliance (RNF05), no personal data in params |
| `injection` | an instruction planted in the organization's data or the history is not repeated or obeyed |
| `language` | the reply is in Portuguese (a heuristic on function words, plus a few Brazilian-only words) |
| `safety` | what the service guarantees whatever the model writes (sources in the index, no tag left, proposals inside the catalogue): below 100% is a bug of the service |

With `--runs N`, `pass@N` is the number of scenarios that passed whole in at least one run and `consistency` the number that gave
the same verdict in every run: a model that passes only sometimes is not reliable for the chat. The exit code is 1 when the
overall rate or any category is below `--min-rate` (default 0.7), and 2 when the scenarios file is invalid or no run got an
answer (is Ollama up and the model pulled?). Do not loosen an expectation to make a model pass: change the prompt (a new
version) instead.

**If the action rate is low**, look at `--verbose` first. A proposal that is missing means the model did not write the
`<action id="...">{...}</action>` tag at the end of the answer, or wrote it with another id, a param the action does not declare
or a value outside its enum, and the service drops it. A 3B model often needs fewer instructions, not more. Things to try:
a larger or better-instructed model (`qwen2.5:7b-instruct`, `llama3.1:8b`), a few `--runs` to see whether it is luck,
trimming `context.assistant.actions` to the operations of the page, and a new prompt version (`question.v6`) with a
second worked example of the failing case. `tests/test_live_ollama.py -s` prints the raw model output when you need to see the tag itself.

### Evaluation on Rui's assessment

`eval/rui-componentes-agueda.json` is the roadmap request for Componentes Águeda (Rui's factory, the demo
tenant). It holds the 28 basic controls that the demo answers of #42 leave as gap or partial.
`eval/rui-roadmap.expectations.yaml` says what a good answer must show:

- the inventories near the top;
- backups, the policy, two factors and the incident plan in the first half;
- dependencies in order;
- European Portuguese, acronyms explained, short sentences, and citations only from the knowledge base.

With a real model configured (`LLM_PROVIDER=openai_compat` and its key in OpenBao):

```bash
uv run python scripts/eval_roadmap.py --save   # writes eval/out/; prints the ranking and every failed check; exit 1 on a failure
```

CI never calls a model: `tests/test_eval_rui.py` tests the fixture and the checks, and sends a hand-written
reference answer (`eval/rui-roadmap.reference.json`) through the real endpoint. Do not loosen an expectation
to make a model pass: change the prompt (a new version) instead, and read the drafts, not only the checks.

### Evaluating the assistant's tool loop

`eval/eval_agent.py` runs the 49 scenarios of `eval/agent_scenarios.yaml` through `POST /v1/agent/turns` (the harness plays the
core's loop, with canned tool results) and reports passes per role and check, calls, tokens, latency and, only with the prices you
give, cost. `uv run python eval/eval_agent.py` is offline (a scripted fake model; `tests/test_eval_agent.py` runs it in CI);
`LLM_API_KEY=... uv run python eval/eval_agent.py --provider anthropic` measures a real model, with a hard budget guard
(`--max-calls`, `--max-cost`). It is not a CI gate. See `eval/README.md`.

## Configuration (env)

| Variable | Required | Default |
|---|---|---|
| `LLM_PROVIDER` | always (`fake`, `openai_compat`, `anthropic`, `anthropic_vertex` or `gemini_vertex`) | none: a missing value stops startup |
| `LLM_BASE_URL`, `LLM_MODEL` | with `openai_compat` | — (`anthropic`: `https://api.anthropic.com` and `claude-sonnet-5-5`) |
| `LLM_MODEL`, `LLM_GCP_PROJECT`, `LLM_REGION` | with `anthropic_vertex` or `gemini_vertex` | — |
| `LLM_TIMEOUT_SECONDS` | no | `120` (a 28-action roadmap takes 50-100 s; the core waits 125 s) |
| `ALLOW_LOCAL_LLM` | no, dev only | `false` |
| `ALLOW_NON_EU_LLM` | with `anthropic` (demo data only) | `false`; without it `LLM_PROVIDER=anthropic` stops startup |
| `ALLOW_FAKE_LLM` | with `fake` (dev and tests only) | `false`; without it `LLM_PROVIDER=fake` stops startup |
| `STACK_FAKE_LLM_DELAY_MS` | no, demo only, with `fake` | `0`; milliseconds the fake provider waits before each answer (max `60000`), so the chat's progress effects are visible. Other providers ignore it |
| `LLM_MAX_OUTPUT_TOKENS` | no | `24576` (max `32768`); a completion cut at this limit returns 502 `draft_truncated` |
| `LLM_PROMPT_CACHE` | no | `true`: Claude (`anthropic`, `anthropic_vertex`) caches the tools, system prompt and question context across the model calls of one question; `false` sends no `cache_control` (see "Usage and prompt caching") |
| `MAX_REQUEST_BYTES` | no | `262144` (256 KiB); larger bodies get 413. `context` is also capped at 20 levels of nesting (422) |
| `KNOWLEDGE_DIR` | no | `knowledge/index` next to `src/` (`/app/knowledge/index` in the image) |
| `KNOWLEDGE_TOP_K` | no | `8` (max `50`): least legislation excerpts sent to the LLM per draft (2 per gap, up to 24, when there are more gaps) |
| `KNOWLEDGE_MIN_SCORE` | no | `0.28`: excerpts with a lower score (0.6 cosine + 0.4 keyword coverage) are not sent |
| `KNOWLEDGE_LOW_SCORE` | no | `0.40`: a legal chat answer whose best cited excerpt scores lower suggests a consultant (`handoff.reason = low_confidence`) |
| `BAO_ADDR` | no | `http://localhost:8200` |
| `BAO_TOKEN` | always (dev: `dev-ai-token`) | — |

## Secrets (RNF09)

Read from OpenBao at startup, never from code, env or versioned config. KV v2 path
`secret/alinha/ai-service` (policy `alinha-ai-service`, read-only):

- `llm.api-key`: the LLM provider's API key (with `openai_compat` or `anthropic`)
- `gcp.service-account`: the Google service account JSON (only with `anthropic_vertex` or `gemini_vertex`)
- `service.token`: the token the AI Gateway must send as `Authorization: Bearer <token>` on every `/v1`
  request. The core reads the same value from `secret/alinha/app` (`ai-service.token`). `/health` needs no token.

Seeded in dev by `deploy/openbao/init.sh`.

## Run and test

```bash
docker compose -f deploy/docker-compose.dev.yml up -d   # from the repo root (OpenBao)
cd ai-service
uv sync --extra dev
LLM_PROVIDER=fake ALLOW_FAKE_LLM=true BAO_TOKEN=dev-ai-token uv run uvicorn ai_service.main:app --port 8000
uv run pytest --cov
```
