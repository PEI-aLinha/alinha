#!/bin/sh
# Checks that the production, staging and demo compose files are valid and fully interpolated: `docker compose config`
# with placeholder values (ci-env.sh), so a typo or a new ${VAR:?} without a value fails in CI and not on the VM.
# CI runs it; locally: sh deploy/test-compose.sh (needs Docker Compose).
set -eu
cd "$(dirname "$0")"
. ./ci-env.sh

docker compose -f docker-compose.prod.yml config --quiet
echo "ok   docker-compose.prod.yml"
docker compose -f docker-compose.prod.yml -f docker-compose.staging.yml config --quiet
echo "ok   docker-compose.prod.yml + docker-compose.staging.yml"
docker compose -f docker-compose.prod.yml -f docker-compose.staging.yml -f docker-compose.demo.yml config --quiet
echo "ok   docker-compose.prod.yml + docker-compose.staging.yml + docker-compose.demo.yml"

# Every ${VAR:?} in the production file must be set by deploy.yml, or the first deploy stops on it.
missing=0
for v in $(grep -o '\${[A-Z_]*:?' docker-compose.prod.yml | sed 's/^\${//; s/:?$//' | sort -u); do
  if ! grep -q "^ *$v: \${{" ../.github/workflows/deploy.yml; then
    echo "FAIL $v is required by docker-compose.prod.yml but deploy.yml does not set it"
    missing=$((missing + 1))
  fi
done
if [ "$missing" -gt 0 ]; then exit 1; fi
echo "ok   deploy.yml sets every required variable"

# The app trusts X-Forwarded-For only from ALINHA_TRUSTED_PROXIES, a regex for the BFF's fixed address. If they
# disagree, the app sees the BFF as every client and the per-IP rate limit applies to everyone at once.
for files in "-f docker-compose.prod.yml" "-f docker-compose.prod.yml -f docker-compose.staging.yml" \
  "-f docker-compose.prod.yml -f docker-compose.staging.yml -f docker-compose.demo.yml"; do
  # shellcheck disable=SC2086
  docker compose $files config --format json | python3 -c '
import json, re, sys
c = json.load(sys.stdin)["services"]
ip = c["bff"]["networks"]["alinha"]["ipv4_address"]
regex = c["app"]["environment"]["ALINHA_TRUSTED_PROXIES"]
if not re.fullmatch(regex, ip):
    sys.exit(f"FAIL ALINHA_TRUSTED_PROXIES {regex!r} does not match BFF_IP {ip}")
' || exit 1
done
echo "ok   ALINHA_TRUSTED_PROXIES matches BFF_IP"

# The AI Service takes client context and is paid per call: only the app may reach it. No published port, and not on
# the proxy network that the VM's reverse proxy joins.
for files in "-f docker-compose.prod.yml" "-f docker-compose.prod.yml -f docker-compose.staging.yml"; do
  # shellcheck disable=SC2086
  docker compose $files config --format json | python3 -c '
import json, sys
c = json.load(sys.stdin)["services"]
ai = c["ai-service"]
if ai.get("ports"):
    sys.exit("FAIL ai-service publishes ports")
if set(ai["networks"]) != {"alinha"}:
    sys.exit("FAIL ai-service must be on the internal network only")
if c["app"]["environment"].get("ALINHA_AISERVICE_BASEURL") != "http://ai-service:8000":
    sys.exit("FAIL the app does not reach the AI Service inside the network")
' || exit 1
done
echo "ok   ai-service is reachable from the internal network only"

# The assistant's tool loop (ADR 0023) is off unless the environment turns it on; only the local demo does by itself.
for expected in "false -f docker-compose.prod.yml" "false -f docker-compose.prod.yml -f docker-compose.staging.yml" \
  "true -f docker-compose.prod.yml -f docker-compose.staging.yml -f docker-compose.demo.yml"; do
  want=${expected%% *}
  # shellcheck disable=SC2086
  env -u ALINHA_ASSISTANT_AGENT_ENABLED docker compose ${expected#* } config --format json | python3 -c '
import json, sys
got = json.load(sys.stdin)["services"]["app"]["environment"].get("ALINHA_ASSISTANT_AGENT_ENABLED")
if got != sys.argv[1]:
    sys.exit(f"FAIL ALINHA_ASSISTANT_AGENT_ENABLED is {got!r}, expected {sys.argv[1]!r}")
' "$want" || exit 1
done
echo "ok   the assistant's tool loop is off by default (on in the local demo only)"

# The env files of the local stacks (make staging-env, demo-env) must satisfy the same rule.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for target in staging-env demo-env; do
  make -s -C .. "$target" ENV_FILE="$tmp/$target" >/dev/null
  python3 -c '
import re, sys
env = dict(line.rstrip("\n").split("=", 1) for line in open(sys.argv[1]))
if not re.fullmatch(env["ALINHA_TRUSTED_PROXIES"], env["BFF_IP"]):
    sys.exit(f"FAIL {sys.argv[2]}: ALINHA_TRUSTED_PROXIES does not match BFF_IP {env['BFF_IP']}")
' "$tmp/$target" "$target" || exit 1
done
echo "ok   make staging-env and demo-env: ALINHA_TRUSTED_PROXIES matches BFF_IP"
