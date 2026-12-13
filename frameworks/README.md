# Framework plugins (versioned catalogues)

Data, not code. Each framework has versioned YAML/JSON catalogues that the Compliance Engine loads
and announces with `CatalogueVersionPublished`.

| Framework | Phase (technical report, 4.1) |
|---|---|
| `nis2-qnrcs/` (NIS2 · RJC / QNRCS) | MVP |
| `soc-cmm/` (SOC-CMM v3, our wording, unreviewed: not in `RELEASES`) | MVP |
| `essential-practices/` (21 plain-language good practices for organisations outside NIS2, our wording) | MVP |
| `gdpr/` | post-MVP |
| `ai-act/` | post-MVP |

```
frameworks/<framework>/vN/catalogue.yaml
frameworks/<framework>/vN/applicability.yaml
frameworks/<framework>/evidence-vN.yaml
frameworks/<framework>/areas-vN.yaml
```

**Evidence maps (alinha#29).** `evidence-vN.yaml` says which provider check is technical evidence for which control of
catalogue version N (`contracts/frameworks/evidence-map.v1.schema.json`). It sits next to `vN/`, not inside it: a
released version is immutable (RNF18), the map is not. Every change must raise its `mappingVersion`
(`scripts/check-immutable-frameworks.sh` refuses one that does not): a provider stores it with each piece of evidence
(code-repository: `mapping_version`), so older evidence keeps the mapping it was read with. Each control must be in
`vN/catalogue.yaml` and `technical: true`: `scripts/validate-frameworks.sh` checks the schema, the Compliance Engine
checks the controls at start-up (`EvidenceMapLoader`) and serves the map with `CatalogueRegistry.evidenceMap(framework,
version)`; providers read it at runtime with `CatalogueRegistry.evidenceControlsFor(provider, check)` (the union over
every offered version) and store `evidenceMappingVersion()` (the sum of the maps' `mappingVersion`) with each piece of
evidence. A version without a map takes no provider evidence. A pass supports the controls; a failure is a gap, never
compliance.

**Area maps.** `areas-vN.yaml` says which of the three areas (`people`, `technology`, `processes`: Pessoas / Tecnologia /
Processos) each control of catalogue version N belongs to (`contracts/frameworks/areas-map.v1.schema.json`). Same rules as
the evidence map: it sits next to `vN/`, every change must raise `mappingVersion` (`scripts/check-immutable-frameworks.sh`),
`scripts/validate-frameworks.sh` checks the schema and `AreaMapLoader` checks at start-up that every control exists and is in
one area only. A control the map does not list is in no area. `AreaScoring` (Compliance Engine) turns an `Evaluation` and
its map into the per-area coverage (share of compliant controls among the evaluated ones, `null` when an area has none),
served additively as `areas` on each framework of `GET /api/dashboard-reports/summary`. Deterministic, never an LLM (RNF05).

**Level scale (ADR 0015).** A catalogue in the v2 format (`contracts/frameworks/catalogue.v2.schema.json`) declares
its own ordered `levels: [{id, label}]`, lowest first, and each control's `level` is one of those ids. A v1 catalogue
(no `levels`, e.g. `nis2-qnrcs/v1`, already released) has the QNRCS compliance levels basic, substantial, high.
`scripts/validate-frameworks.sh` picks the schema by the presence of `levels:`. A catalogue that declares `levels`
gets no implicit evidence bars (#26), and no catalogue sets one until evidence can be attached (ADR 0008). The
version that comes with evidence upload declares `requiredStrength: DOCUMENT_VERIFIED` and
`requiredStrengthTechnical: TECHNICALLY_VERIFIED` for `high` (QNRCS) and for 4 and 5 (SOC-CMM).

**RNF18 — a new version without recompiling or redeploying.** Catalogues do NOT go inside the jar:
the Compliance Engine reads them at runtime (folder mounted into the container, or imported into the database),
and this folder is the versioned source that gets published. A new version of a regulation = a new `vN/` folder;
a published version is never edited (older assessments keep pointing at the version they were made with — RNF05).

**Released versions.** `RELEASES` lists the published versions (`framework/vN`, one per line). New assessments are
offered only those (`alinha.frameworks.released-only`, on by default, off in the demo profile), so a draft version can
sit here without anyone starting an assessment on it. A line that names no catalogue folder stops the start-up.
An assessment already made with a version keeps reading it from its folder, even if the version leaves `RELEASES`:
unlisting stops new starts only, and the folder must stay. `scripts/check-immutable-frameworks.sh` refuses, in CI,
any change to a version that `RELEASES` on `main` lists or ever listed.

They live in the main repo (not in submodules) because they have no frontend or backend of their own.
