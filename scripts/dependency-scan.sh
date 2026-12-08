#!/usr/bin/env bash
# Dependency scan (Trivy, alinha#38): known vulnerabilities in every lockfile of the repo and of the plugins checked
# out under plugins/: gradle.lockfile, pnpm-lock.yaml, uv.lock, requirements*.txt.
#
# Fails on a HIGH or CRITICAL vulnerability that has a fixed version: upgrade it (a Gradle platform above a BOM's
# version is fine, see libs.versions.toml). One that cannot be upgraded yet goes in .trivyignore.yaml at the root,
# with the reason and a date to look again (docs/security-checks.md). Needs Docker. Run locally:
# ./scripts/dependency-scan.sh
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/lib-require-plugins.sh
require_plugins

# 0.77 reads uv.lock; the 0.58 of the AI Service image scan (ci.yml) does not.
IMAGE=aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36

args=(fs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1
  --skip-dirs '**/node_modules' --skip-dirs '**/build' --skip-dirs '**/.venv' --skip-dirs .claude)
if [ -f .trivyignore.yaml ]; then args+=(--ignorefile /src/.trivyignore.yaml); fi

docker run --rm -v "$PWD:/src:ro" "$IMAGE" "${args[@]}" /src
