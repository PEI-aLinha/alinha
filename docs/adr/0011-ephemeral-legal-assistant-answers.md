# ADR 0011 — The legal assistant answers the client without a consultant's approval

- **Status:** superseded in part by ADR 0016 (stored conversations and history)
- **Date:** 2026-12-04
- **Issues:** #193 (FR21 legal assistant)
- **Refs:** `docs/ai-assistant.md`, CLAUDE.md ("AI drafts, humans decide", RNF11, RNF13, RNF14)

## Context
CLAUDE.md states the domain invariant "Nothing AI-generated reaches the client without a consultant's approval. In the
MVP that approval is the roadmap validation (`RoadmapValidated`)." FR21 asks for an assistant that answers a legal
question on the page, where the client is the person who asked it. Routing every answer through a consultant would
make it unusable, and there is no draft to validate: the answer is a single reply to a question, not a change to
the platform's data.

## Decision
- **The assistant's answer is the deliberate exception to that invariant.** It reaches the client unapproved because
  the client is the person asking, the answer changes no platform data and is never used as a decision.
- **What replaces the approval.**
  - The answer is labelled `aiGenerated` (AI Act) and always carries its sources: the excerpts of the reference
    legislation it cites. The output checks refuse an answer with no sources or with a source that does not match.
  - The answer is ephemeral: nothing is stored, there is no history and no follow-up memory. The client cannot act on
    it inside the platform; it is advice to read, and the consulting team can be reached in the chat.
  - A question the legislation does not cover gets the platform's own text, pointing to the team in the chat, never
    the model's guess.
  - One audit event records the provenance (model, prompt version, sources, date) and never the question (RNF14).
- **Every other AI output keeps the rule.** Roadmap drafts still need `RoadmapValidated`, and any future AI artefact
  that changes platform data goes through consultant approval.

## Considered options
- **Route the assistant's answer through a consultant.** Correct by the invariant, but the person waits for a human to
  relay a paragraph of legislation, which defeats FR21.
- **Show the answer only to consultants.** Removes the feature for the analyst and the designated officer, the people
  who ask what a control means.
- **Relax the invariant for "read-only" AI output in general.** Too broad: it would also cover reports and summaries
  that the client may treat as an assessment result.

## Consequences
- The exception is named in one place (`docs/ai-assistant.md` and this ADR), so a later AI feature cannot claim it by
  analogy without its own decision.
- The approval invariant stays as written for everything that writes: the tests and reviews check it against
  `RoadmapValidated`.
- If the assistant later gains history, stored answers or a "apply this suggestion" action, this ADR must be revisited
  before that ships.
