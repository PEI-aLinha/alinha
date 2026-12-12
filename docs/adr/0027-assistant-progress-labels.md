# ADR 0027 — Human progress texts for the assistant's tools

- **Status:** accepted
- **Date:** 2026-12-12
- **Amends:** ADR 0020 and ADR 0023 (the `consulting` status event)
- **Refs:** ADR 0020, 0023, 0026

## Context
While the assistant looked data up, the person read «A consultar: <tool>». It said little, and gave no sense of how far
the work had come.

## Decision
- **The core writes the text, per tool.** `AssistantToolSpec.progress` (optional, European Portuguese, at most 120 characters,
  validated like `label`) is the sentence shown while the tool runs («A ver os seus riscos mais altos…»). Without it the
  core says «A consultar: <label>». The core adds «A preparar a proposta para si…» while it checks a proposal. The model
  never writes any of it, and no model token is streamed (ADR 0020 stands).
- **`status` may carry `step`.** `{"stage":"consulting","label":"...","step":N}`: N counts the tools run in this turn from 1.
  The total is not known (it depends on the model), so there is none. A client ignores fields it does not know.
- **The client keeps the list.** The shell ticks the texts of finished steps and shows the active one with a highlight.
  The highlight is CSS only (`background-position`), off with `prefers-reduced-motion` and in forced colours; the
  contrast of its lowest tone is above 4.5:1 in both themes. Only the active line is a live region.

## Consequences
- Plugins may give their tools a `progress` text at their own pace; the default keeps working.
- Older shells show the new label as before and ignore `step`.
