# ADR 0017 — The assistant knows the organization's own data

- **Status:** accepted
- **Date:** 2026-12-07
- **Issues:** #350 (assistant chat), PR #353
- **Refs:** ADR 0016, ADR 0011; RNF03, RNF05, RNF07/08, RNF12–RNF14; `docs/ai-assistant.md`

## Context
The chat answered from the reference legislation only. A person asking "que riscos devo tratar primeiro?" or "isto
aplica-se a nós?" got a generic answer, because the assistant knew nothing about their company. The data exists in
the plugins (organization profile, assets, risks, assessment, roadmap), but the core must not depend on plugins.

## Decision
- **A core SPI, implemented by plugins.** `core.aigateway.AssistantContextProvider` (`id`, `label`,
  `contextFor(AssistantCaller)`) returns a small `AssistantContextSection` of facts (`label`, `value`). Plugins
  register beans in their `internal` package; the core collects every bean (`OrganizationContextCollector`). The
  dependency points from plugin to core, as for every named interface.
- **Providers in the MVP:** organization (`org:organization`: name, sector, size, NIS2 classification, applicable
  frameworks), risk-assets (`org:assets`, `org:risks`: counts and the top 10 by criticality/level), assessment
  (`org:assessment`: status, the Compliance Engine's stored results, top gaps, roadmap state).
- **Permission per provider.** Each provider checks the caller's permission for its data with `AssistantCaller.can`,
  the same permission its own endpoint requires, and mirrors that endpoint's release rules (the risk register and the
  roadmap reach the client only once validated). Without it the provider returns null. The tenant is the token's
  (TenantContext, RNF03); every read is tenant-filtered.
- **Facts, never judgements.** Statuses and levels come from the Compliance Engine or stored results (RNF05). Nothing
  AI-generated that a consultant has not approved is included (RNF12). No people: providers leave out names, emails
  and phone numbers.
- **What leaves the core.** Only for the chat (`AiQuestionRequest.includeOrganizationContext = true`), the sections go
  under `context.untrusted.organization` as `{id: "org:<id>", label, facts: [{label, value}]}`: data, never
  instructions. The whole context, sections included, then goes through the `Redactor` (RNF13) and the contract's
  limits. The page assistant (`/api/ai/assistant/ask`) does not send them.
- **Size caps.** At most 30 facts per section, 120 characters per label and 300 per value, 24 KiB for all sections;
  sections past the cap are left out (logged by id).
- **Failures never fail the answer.** A provider that throws is skipped and logged with its exception type only.
- **Citations.** Prompt `question.v3` cites a section as `[org:<id>]`. The AI Service returns the cited sections in
  the additive, optional `AiDraft.organizationSources` (`{kind: organization, id, label}`). The gateway accepts only ids
  the request sent, each cited in the text, and refuses any other `[org:...]` citation (`UNKNOWN_SOURCE`,
  `CITATION_NOT_A_SOURCE`). The label shown is the core's, never the AI Service's. A legal statement still needs a
  legislation excerpt; a question only about the company may be answered from its data alone.
- **Storage and display.** A reply stores the cited ids next to the legislation references (`assistant_message.sources`,
  `org:` prefix, no migration). The API returns them apart (`ConversationMessage.organizationSources`), and the chat
  shows them as «Dados da organização: Riscos». Provenance (RNF14) records them by id.

## Consequences
- More useful answers, with the facts traceable to the platform's own data.
- Free-text fields (an asset's name, a risk's description) may contain people's names that the `Redactor` cannot
  detect, and they reach the AI Service. Accepted risk: they are the organization's own records, bounded and sent per
  permission; the forms' hints ask for no personal data.
- An answer citing only the organization's data may state facts about the company, not the law: an answer that cites
  no legislation excerpt but speaks of the law (articles, decrees, NIS2, RGPD, obligations, fines, deadlines) is "not
  answered" (AI Service `makes_uncited_legal_claim`, core `LEGAL_CLAIM_NOT_CITED`).
- More data leaves the core to the AI Service: bounded, redacted, per permission. A plugin adding a provider must
  follow the rules in the SPI's KDoc; a review should check its permission and that it carries no personal data.
- Contract v1 grows only by optional fields; `question.v2` and `question.v3` stay published, `question.v4` (v3 with a worked example and a citation checklist, after the live checks of `ai-service/tests/test_live_ollama.py`) is current.
