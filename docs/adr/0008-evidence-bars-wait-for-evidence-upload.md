# ADR 0008 — The evidence bar for the highest levels waits until evidence can be attached

- **Status:** accepted
- **Date:** 2026-12-02
- **Issues:** #26 (evidence strength), #234
- **Refs:** `docs/compliance-engine.md` ("Evidence strength"), `QNRCS_LEVELS`, `frameworks/soc-cmm/v1`, ADR 0015

## Context
#26 (PR #181) gates control status on evidence strength. The QNRCS `high` level needs a verified document, or a
technical check for a technical control, and SOC-CMM 4 and 5 need the same. In the MVP an organization cannot attach
documents, and assessment submit passes no evidence. So every essential entity (target high) would get all its `high`
controls as partial (`WEAK_EVIDENCE`), stay at substantial, and never reach its target. The reason and the strength
are not stored or shown yet, and the roadmap would turn those gaps into actions nobody can close.

## Decision
- **Option A of #234: until evidence can be attached, every level accepts the answers.** `QNRCS_LEVELS` (the scale
  of the released `nis2-qnrcs/v1`) and `soc-cmm/v1` declare no `requiredStrength`.
- The mechanism stays: catalogue schema v2 `levels[].requiredStrength` / `requiredStrengthTechnical`, the strength on
  every `ControlEvaluation`, and failing technical evidence from a provider still makes a gap.
- **The bars come with a new catalogue version** shipped together with evidence upload, with the stored and visible
  reason and strength (option B). Existing assessments keep the catalogue version they were made with (RNF18).
- **The catalogue version alone does not fix a v1 result.** `nis2-qnrcs/v1` declares no `levels`, so its scale is
  `QNRCS_LEVELS` in the code. Removing the bar therefore changes what a new evaluation of a v1 assessment gives.
  Stored results are not recomputed on read, and `ControlRules.VERSION` (`engineVersion`, now
  `controls-2026.12-v3`) tells which rules produced each one (RNF05).

## Considered options
- **B now: ship the bars with stored and visible `reason`/`strength` and evidence upload.** The right end state, but
  upload is not in the MVP sprint plan, and shipping the bars first blocks every essential entity.
- **Bars behind a runtime switch.** It would make the same catalogue version give different results depending on
  configuration, which breaks deterministic, versioned rules (RNF05).

## Consequences
- An essential entity can reach `high` from its answers alone in the MVP, as with the v1 rules on `main`. Its result
  is self-reported, and the `strength` field says so.
- Evidence upload must come with the new catalogue versions (QNRCS: `high` → `DOCUMENT_VERIFIED`, technical
  `TECHNICALLY_VERIFIED`; SOC-CMM: 4 and 5, the same) and with the reason and strength shown in results and the
  roadmap.
