#!/usr/bin/env bash
# OWASP ZAP baseline (alinha#38, NFR06): spiders a running stack for a minute and runs ZAP's passive rules (headers,
# cookies, information leaks). No attack is sent, so it is safe against any stack you own.
# Usage: scripts/zap-baseline.sh <url> [report dir]   e.g. after `make staging`: scripts/zap-baseline.sh http://localhost:8088
#
# Fails on a High alert, or when ZAP itself fails. Medium and lower are in the report, not blocking. A rule that does
# not apply goes in deploy/zap/rules.tsv as IGNORE, with the reason (docs/security-checks.md). Needs Docker.
set -euo pipefail
cd "$(dirname "$0")/.."

target=${1:?usage: zap-baseline.sh <url> [report dir]}
reports=${2:-zap-report}
IMAGE=ghcr.io/zaproxy/zaproxy:2.17.1@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c

# The stack publishes on the host's localhost: Linux shares the host network; Docker Desktop reaches it by name.
network=(--network host)
if [ "$(uname)" = Darwin ]; then
  network=(--network bridge) # not empty: macOS's bash 3.2 calls an empty array unbound under set -u
  target=${target/\/\/localhost/\/\/host.docker.internal}
  target=${target/\/\/127.0.0.1/\/\/host.docker.internal}
fi

mkdir -p "$reports"
reports=$(cd "$reports" && pwd)
cp deploy/zap/rules.tsv "$reports/rules.tsv"
chmod 777 "$reports" # ZAP runs as uid 1000 and writes the reports here

status=0
docker run --rm "${network[@]}" -v "$reports:/zap/wrk:rw" "$IMAGE" \
  zap-baseline.py -t "$target" -c rules.tsv -m 1 -j -r zap-report.html -J zap-report.json -I || status=$?
# -I: warnings never fail; 0 or 2 is a finished scan, anything else is ZAP failing.
if [ "$status" -ne 0 ] && [ "$status" -ne 2 ]; then
  echo "ERROR: ZAP exited with $status" >&2
  exit 1
fi

node scripts/security-gates.mjs zap "$reports/zap-report.json" deploy/zap/rules.tsv
