#!/bin/sh
# Checks the web image's Nginx rules (alinha.conf.template): what must never be public returns 404, and the shell
# gets its security headers. Runs Nginx alone, with the same template and snippets as deploy/Dockerfile.web, so no
# upstream is needed. CI runs it; locally: sh deploy/nginx/test-routes.sh (needs Docker and curl).
set -eu
cd "$(dirname "$0")"

NAME=alinha-nginx-routes-test
ECHO=alinha-nginx-routes-test-bff
NET=alinha-nginx-routes-test
cleanup() {
  docker rm -f "$NAME" "$ECHO" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
  rm -f "${ECHO_CONF:-}"
}
trap cleanup EXIT
cleanup

HTML=$(mktemp -d)
echo '<!doctype html><title>shell</title>' >"$HTML/index.html"
chmod -R a+rX "$HTML"

# A user network gives Nginx Docker's DNS (127.0.0.11), which the template's resolver points at.
docker network create "$NET" >/dev/null
# A stand-in BFF (bff:8081) that answers with the Host and X-Forwarded-Host it received.
ECHO_CONF=$(mktemp)
printf '%s\n' 'server { listen 8081; location / { default_type text/plain; return 200 "host=$http_host xfh=$http_x_forwarded_host"; } }' >"$ECHO_CONF"
chmod a+r "$ECHO_CONF"
docker run -d --name "$ECHO" --network "$NET" --network-alias bff \
  -v "$ECHO_CONF:/etc/nginx/conf.d/default.conf:ro" nginxinc/nginx-unprivileged:1.27-alpine >/dev/null
docker run -d --name "$NAME" --network "$NET" -p 127.0.0.1::80 -e TRUSTED_PROXY_CIDR=127.0.0.1/32 \
  -e ALINHA_PUBLIC_URL=https://alinha.test \
  -v "$PWD/alinha.conf.template:/etc/nginx/templates/default.conf.template:ro" \
  -v "$PWD/proxy-headers.conf:/etc/nginx/snippets/proxy-headers.conf:ro" \
  -v "$PWD/security-headers.conf:/etc/nginx/snippets/security-headers.conf:ro" \
  -v "$PWD/spa-headers.conf:/etc/nginx/snippets/spa-headers.conf:ro" \
  -v "$PWD/keycloak-proxy.conf:/etc/nginx/snippets/keycloak-proxy.conf:ro" \
  -v "$HTML:/usr/share/nginx/html:ro" nginxinc/nginx-unprivileged:1.27-alpine >/dev/null
PORT=$(docker port "$NAME" 80/tcp | head -1 | sed 's/.*://')
BASE="http://127.0.0.1:$PORT"
for _ in $(seq 1 30); do curl -fsS -o /dev/null "$BASE/" 2>/dev/null && break; sleep 1; done

failures=0
expect_status() {
  got=$(curl -s -o /dev/null -w '%{http_code}' "$BASE$2")
  if [ "$got" = "$1" ]; then echo "ok   $1 $2"; else echo "FAIL $2: expected $1, got $got"; failures=$((failures + 1)); fi
}
expect_header() {
  if curl -s -D - -o /dev/null "$BASE$1" | grep -qi "^$2"; then echo "ok   $1 has $2"
  else echo "FAIL $1: no $2 header"; failures=$((failures + 1)); fi
}
expect_no_header() {
  if curl -s -D - -o /dev/null "$BASE$1" | grep -qi "^$2"; then echo "FAIL $1: must not have $2"; failures=$((failures + 1))
  else echo "ok   $1 has no $2"; fi
}

# Never public (deploy/DEPLOYMENT.md): reached only through the SSH tunnel to Keycloak.
for path in /kc/admin /kc/admin/ /kc/admin/master/console/ /kc/admin/realms/alinha/users \
  /kc/realms/master /kc/realms/master/protocol/openid-connect/token /kc/realms/master/account \
  /kc/metrics /kc/health /kc/health/ready; do
  expect_status 404 "$path"
done

# The shell: index and SPA routes, with the CSP and the other security headers.
expect_status 200 /
expect_status 200 /portfolio/acme/dashboard
for path in / /portfolio /index.html; do
  expect_header "$path" 'content-security-policy:'
  expect_header "$path" 'strict-transport-security:'
  expect_header "$path" 'x-frame-options:'
done
# Keycloak's pages have inline scripts: the shell's CSP must not reach them (502 here: no Keycloak upstream).
expect_no_header /kc/realms/alinha/account 'content-security-policy:'
expect_header /kc/realms/alinha/account 'x-frame-options:'

# The upstreams get the host of ALINHA_PUBLIC_URL, whatever Host the client sends (proxy-headers.conf).
forwarded=$(curl -s -H 'Host: evil.example' "$BASE/api/health")
if [ "$forwarded" = "host=alinha.test xfh=alinha.test" ]; then echo "ok   a forged Host reaches the BFF as the public host"
else echo "FAIL forged Host: the BFF got '$forwarded'"; failures=$((failures + 1)); fi

# Login actions send mail (registration, password reset): past the burst, one address gets 429. 502 before that,
# because there is no Keycloak upstream here. Last, so the limit does not affect the checks above.
limited=0
for _ in $(seq 1 20); do
  got=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/kc/realms/alinha/login-actions/registration")
  if [ "$got" = 429 ]; then limited=$((limited + 1)); fi
done
if [ "$limited" -gt 0 ]; then echo "ok   login actions rate limited ($limited of 20 got 429)"
else echo "FAIL login actions: no 429 after 20 requests"; failures=$((failures + 1)); fi
expect_status 502 /kc/realms/alinha/protocol/openid-connect/certs

# The AI suggestions request still goes to the BFF (200 from the stand-in BFF), with a read timeout above the core's
# AI read timeout (125 s), so the browser never gets a 504 while the core still waits for the AI (alinha#357).
for path in /api/assessment/assessments/a1/ai-suggestions /api/assessment/assessments/a1 \
  /api/ai/assistant/ask /api/assistant/conversations/c1/messages/stream \
  /api/assistant/conversations/c1/actions/a1/continue /api/assistant/conversations/c1/actions/a1/continue/stream; do
  body=$(curl -s "$BASE$path")
  case "$body" in host=*) echo "ok   $path reaches the BFF" ;; *) echo "FAIL $path: did not reach the BFF ('$body')"; failures=$((failures + 1)) ;; esac
done
if docker exec "$NAME" nginx -T 2>/dev/null | grep -A5 'ai-suggestions\$' | grep -q 'proxy_read_timeout 135s;'; then
  echo "ok   ai-suggestions waits 135 s for the BFF"
else echo "FAIL ai-suggestions: no proxy_read_timeout 135s"; failures=$((failures + 1)); fi
if docker exec "$NAME" nginx -T 2>/dev/null | grep -A5 'ai/assistant/ask|' | grep -q 'proxy_read_timeout 135s;'; then
  echo "ok   the assistant waits 135 s for the BFF"
else echo "FAIL assistant: no proxy_read_timeout 135s"; failures=$((failures + 1)); fi

if [ "$failures" -gt 0 ]; then echo "$failures check(s) failed"; exit 1; fi
echo "All Nginx route checks passed"
