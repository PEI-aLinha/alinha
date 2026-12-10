#!/usr/bin/env bash
# Static analysis (Semgrep, alinha#38, NFR06): the OWASP Top 10 rules and the language rule sets over the main repo and
# every plugin checked out under plugins/ (Kotlin, TypeScript/React, Python, secrets).
#
# Fails on any ERROR, HIGH or CRITICAL finding and on a scan that read no file (scripts/security-gates.mjs); WARNING,
# MEDIUM, LOW and INFO are printed for review, not blocking. The rule sets are fetched at run time and not pinned, and
# WARNING is the bulk of the OWASP set: blocking on it would let a new upstream rule fail any PR (docs/security-checks.md).
# A false positive gets `nosemgrep: <rule id>` at the end of the flagged line, with the reason in a comment on that
# line or the one above (docs/security-checks.md). Needs Docker. Run locally: ./scripts/semgrep.sh
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/lib-require-plugins.sh
require_plugins

IMAGE=semgrep/semgrep:1.140.0@sha256:4372a1de903521f9f10f877b6caf15d150d17e1ca592582682c8d02b77cbd4f6
RULESETS=(p/owasp-top-ten p/kotlin p/typescript p/react p/javascript p/python p/secrets)
# Tests hold fake secrets and unsafe inputs on purpose; build output and dependencies are not ours. The last five are
# gitignored local files (--no-git-ignore below): staging secrets, coverage, ZAP reports and the built Keycloak theme.
EXCLUDES=(node_modules build dist .gradle .venv .claude '*.test.*' 'src/test' 'tests' '.env*' coverage htmlcov zap-report dist_keycloak)

# First-party GitHub actions on a major tag (actions/checkout@v4) are accepted; third-party ones are pinned by commit.
EXCLUDED_RULES=(yaml.github-actions.security.github-actions-mutable-action-tag.github-actions-mutable-action-tag)

args=(scan --metrics off --json --quiet
  # Plugins are git submodules: git's file list of this repo does not include them, so list the files instead.
  --no-git-ignore)
for ruleset in "${RULESETS[@]}"; do args+=(--config "$ruleset"); done
for pattern in "${EXCLUDES[@]}"; do args+=(--exclude "$pattern"); done
for rule in "${EXCLUDED_RULES[@]}"; do args+=(--exclude-rule "$rule"); done

report=$(mktemp)
trap 'rm -f "$report"' EXIT
# Without --error Semgrep exits 0 with findings too: a non-zero exit is Semgrep itself failing, and fails here.
docker run --rm -v "$PWD:/src:ro" -w /src "$IMAGE" semgrep "${args[@]}" > "$report"

node scripts/security-gates.mjs semgrep "$report"
