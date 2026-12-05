#!/usr/bin/env bash
# Post-deploy smoke test against the public URL (alinha#203): `up --wait` only proves each container is healthy, not
# that the public path works end to end. Usage: smoke-test.sh <public-url> [attempts]
#   /                    -> the shell (an HTML page with the app's root element)
#   /api/me              -> 401 (nginx -> BFF -> session check; a 502/504 means the BFF cannot reach the app or is down)
#   /kc/realms/alinha    -> 200 (Keycloak answers behind /kc/)
# Retries each check, because the reverse proxy may need a moment after `up --wait`.
set -uo pipefail

base=${1:?usage: smoke-test.sh <public-url> [attempts]}
base=${base%/}
attempts=${2:-10}
fail=0

check() { # name, expected status, path, [body pattern]
  local name=$1 want=$2 path=$3 pattern=${4:-} got="" body i
  for ((i = 1; i <= attempts; i++)); do
    body=$(mktemp)
    got=$(curl -s -o "$body" -w '%{http_code}' --max-time 10 "$base$path" 2>/dev/null || true)
    if [[ "$got" == "$want" ]] && { [[ -z "$pattern" ]] || grep -q "$pattern" "$body"; }; then
      rm -f "$body"
      echo "ok     $name: $path -> $got"
      return
    fi
    rm -f "$body"
    sleep 3
  done
  echo "ERROR  $name: $path answered ${got:-nothing}, expected $want${pattern:+ with '$pattern'}"
  fail=1
}

check "the shell is served" 200 / 'id="root"'
check "the BFF reaches the session check" 401 /api/me
check "Keycloak is reachable behind /kc/" 200 /kc/realms/alinha

exit $fail
