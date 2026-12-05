# ADR 0012 — Plugin-to-plugin dependencies on another plugin's `api`

- **Status:** accepted
- **Date:** 2026-12-05 (proposed and accepted)
- **Issues:** #198 (this change), alinha#239 (roadmap ranked by risks), risk-assets#6 (US36)
- **Refs:** `CLAUDE.md` ("Architecture rules", "Don't"), `backend/app/src/test/kotlin/pt/alinha/ModularityTest.kt`,
  `core.compliance.RoadmapActions`

## Context
`CLAUDE.md` said two things that did not agree. The architecture rules let a plugin use "other plugins' base
package, `.api` and `.events`", and synchronous plugin-to-plugin calls go "through `api/` only". The "Don't" list
said "Don't add dependencies between plugins". A plugin cannot call another plugin's `api` without a compile-time
dependency on it, since plugins are compile-time modules of one Spring Modulith application (not jars loaded at
runtime, not services).

The first real case is the roadmap ranking (#198): the assessment plugin ranks its roadmap by the risk levels that
Risk & Assets computes, so it needs `RiskAssetsApi`. Risk & Assets also needs the roadmap (to link a risk to the
actions that mitigate it). Depending on each other would be a cycle, so that direction goes through a core interface,
`core.compliance.RoadmapActions`, which assessment implements.

## Decision
A feature or provider plugin may depend on another plugin, under all of these conditions:

- **Scope: synchronous calls to the other plugin's `api` package only** (and its `events` types, which are already
  allowed for asynchronous use). Never `internal`, never its web layer, its entities or its database schema.
- **Declared** in the Gradle build (`implementation(project(":<id>"))`) and in the depending plugin's
  `plugin.yaml`, so a reader of the manifest sees what the plugin needs.
- **No cycles.** When two plugins would need each other, one direction goes through a core named interface that the
  other plugin implements (as `RoadmapActions`), and the caller injects it with `ObjectProvider` and treats a missing
  bean as "not available".
- **Enforced by `ModularityTest`** (`modules.verify()`): it fails on an access to another plugin's `internal` and on a
  cycle. The test is never weakened, and no `@NamedInterface` is added just to make it pass.
- The depending plugin must still work when the other plugin's answer is missing or fails (optional bean, caught
  failure, documented fallback), so one plugin's fault does not take down another's endpoint.
- The core still never depends on a plugin.

## Consequences
- `CLAUDE.md`'s "Don't" line now says the same as the architecture rules and links here.
- Building one plugin now builds the plugins it depends on; a change to a plugin's `api` must keep its dependents
  compiling (same rule as contracts: additive, or a v2 kept next to v1).
- `plugin.yaml` has no modelled key for this yet: `PluginManifest` and `PluginYamlConsistencyTest` would have to
  learn a `uses` list (an unknown key fails that test, which is why a first `uses` key was dropped). Until then the
  dependency is recorded in `build.gradle.kts` with a comment, and in `plugin.yaml` as a comment
  (`# uses (synchronous, api package only): ...`). Modelling the key is the follow-up.
- Rejected alternatives: everything through events (the ranking is computed on every read, so an eventual copy of
  the risk levels would be stale and duplicated per tenant), and moving the risk levels into the core (the core
  would then hold a plugin's domain).
