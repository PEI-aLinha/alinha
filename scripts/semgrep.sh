#!/usr/bin/env bash
# Static analysis (Semgrep, alinha#38, NFR06): the OWASP Top 10 rules and the language rule sets over the main repo and
# every plugin checked out under plugins/ (Kotlin, TypeScript/React, Python, secrets).
#
# Fails on any ERROR finding (high) and on a scan that read no file; WARNING and lower are printed, not blocking.
# A false positive gets `nosemgrep: <rule id>` at the end of the flagged line, with the reason on the line above
# (docs/security-checks.md). Needs Docker. Run locally: ./scripts/semgrep.sh
set -euo pipefail
cd "$(dirname "$0")/.."

IMAGE=semgrep/semgrep:1.140.0@sha256:4372a1de903521f9f10f877b6caf15d150d17e1ca592582682c8d02b77cbd4f6
RULESETS=(p/owasp-top-ten p/kotlin p/typescript p/react p/javascript p/python p/secrets)
# Tests hold fake secrets and unsafe inputs on purpose; build output and dependencies are not ours.
EXCLUDES=(node_modules build dist .gradle .venv .claude '*.test.*' 'src/test' 'tests')

args=(scan --metrics off --json --quiet
  # Plugins are git submodules: git's file list of this repo does not include them, so list the files instead.
  --no-git-ignore)
for ruleset in "${RULESETS[@]}"; do args+=(--config "$ruleset"); done
for pattern in "${EXCLUDES[@]}"; do args+=(--exclude "$pattern"); done

report=$(mktemp)
trap 'rm -f "$report"' EXIT
# Without --error Semgrep exits 0 with findings too: a non-zero exit is Semgrep itself failing, and fails here.
docker run --rm -v "$PWD:/src:ro" -w /src "$IMAGE" semgrep "${args[@]}" > "$report"

python3 - "$report" <<'EOF'
import json
import sys

report = json.load(open(sys.argv[1]))
scanned = len(report["paths"]["scanned"])
results = report["results"]
for r in sorted(results, key=lambda r: (r["extra"]["severity"] != "ERROR", r["path"], r["start"]["line"])):
    print(f'{r["extra"]["severity"]:8} {r["path"]}:{r["start"]["line"]}  {r["check_id"]}')
errors = [r for r in results if r["extra"]["severity"] == "ERROR"]
print(f"Semgrep: {scanned} files, {len(results)} findings, {len(errors)} blocking (ERROR)")
if scanned == 0:
    sys.exit("ERROR: Semgrep scanned no file: a broken checkout or exclude pattern, not a clean result")
if errors:
    sys.exit("ERROR: fix each ERROR above, or mark a false positive (docs/security-checks.md)")
EOF
