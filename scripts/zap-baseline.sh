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
IMAGE=ghcr.io/zaproxy/zaproxy:2.16.1@sha256:7840969c7c9fead565bf9734b12f49f6886db90b1d35b1f74d79710bbd081dab

# The stack publishes on the host's localhost: Linux shares the host network; Docker Desktop reaches it by name.
network=(--network host)
if [ "$(uname)" = Darwin ]; then
  network=()
  target=${target/\/\/localhost/\/\/host.docker.internal}
  target=${target/\/\/127.0.0.1/\/\/host.docker.internal}
fi

mkdir -p "$reports"
cp deploy/zap/rules.tsv "$reports/rules.tsv"
chmod 777 "$reports" # ZAP runs as uid 1000 and writes the reports here

status=0
docker run --rm "${network[@]}" -v "$PWD/$reports:/zap/wrk:rw" "$IMAGE" \
  zap-baseline.py -t "$target" -c rules.tsv -m 1 -j -r zap-report.html -J zap-report.json -I || status=$?
# -I: warnings never fail; 0 or 2 is a finished scan, anything else is ZAP failing.
if [ "$status" -ne 0 ] && [ "$status" -ne 2 ]; then
  echo "ERROR: ZAP exited with $status" >&2
  exit 1
fi

python3 - "$reports/zap-report.json" <<'EOF'
import json
import sys

RISK = {"3": "High", "2": "Medium", "1": "Low", "0": "Info"}
report = json.load(open(sys.argv[1]))
alerts = [a for site in report.get("site", []) for a in site.get("alerts", [])]
for a in sorted(alerts, key=lambda a: -int(a["riskcode"])):
    print(f'{RISK[a["riskcode"]]:6} {a["pluginid"]:>6}  {a["name"]} ({a["count"]})')
high = [a for a in alerts if a["riskcode"] == "3"]
print(f"ZAP baseline: {len(alerts)} alerts, {len(high)} High (blocking)")
if high:
    sys.exit("ERROR: fix each High alert above, or IGNORE its rule in deploy/zap/rules.tsv with the reason")
EOF
