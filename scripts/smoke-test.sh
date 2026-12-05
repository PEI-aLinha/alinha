#!/usr/bin/env bash
# Post-deploy smoke test (alinha#203): opens the public URL and checks what a healthy deploy answers.
#   /                  200 and the shell's HTML (the web container serves the frontend)
#   /api/me            401 (the BFF is up and reaches its session check; 502/504 means the BFF cannot reach the app)
#   /kc/realms/alinha  200 (Keycloak is up and has the realm)
# Usage: scripts/smoke-test.sh <public-url>   e.g. https://alinha.example.pt
set -uo pipefail

base="${1:-}"
if [[ -z "$base" ]]; then
  echo "usage: $0 <public-url>" >&2
  exit 2
fi
base="${base%/}"

fail=0
check() { # check <description> <path> <expected status> [expected body text]
  local description=$1 path=$2 expected=$3 text=${4:-} body status
  body=$(mktemp)
  status=$(curl -sS -o "$body" -w '%{http_code}' --max-time 20 --retry 3 --retry-delay 3 --retry-connrefused \
    -H 'Accept: application/json, text/html' "$base$path" 2>/dev/null) || status=000
  if [[ "$status" != "$expected" ]]; then
    echo "FAIL  $description: $path answered $status, expected $expected"
    fail=1
  elif [[ -n "$text" ]] && ! grep -q -- "$text" "$body"; then
    echo "FAIL  $description: $path answered $status but not with the expected content ($text)"
    fail=1
  else
    echo "ok    $description: $path -> $status"
  fi
  rm -f "$body"
}

check "the shell is served" / 200 'id="root"'
check "the BFF answers and asks for a session" /api/me 401
check "Keycloak has the realm" /kc/realms/alinha 200

exit $fail
