# Performance smoke test (NFR16)

`perf/k6/smoke.js` is a [k6](https://k6.io) script for NFR16: **50 concurrent users**, reads p95 < 500 ms, assessment
submit p95 < 2 s (LLM calls excluded — the submit path has none). It runs against the local dev stack, hits the
backend directly on `:8080` with a bearer token, and records results in [`results.md`](results.md).

## 1. Start the stack

```bash
docker compose -f deploy/docker-compose.dev.yml up -d
BAO_TOKEN=dev-app-token SPRING_PROFILES_ACTIVE=demo ./gradlew :app:bootRun   # backend on :8080
```

The `demo` profile seeds the organizations (including the one below) and the answered draft NIS2 assessment the
submit needs. Keycloak is on `http://localhost:8180`.

## 2. One-time Keycloak setup

The dev realm is imported without a way to get a token from a shell: the `bff` client has
`directAccessGrantsEnabled: false` and every dev user has the `CONFIGURE_TOTP` required action (which the password
grant refuses). Both are deliberate for humans and useless for a load test. Open a shell in the container:

```bash
docker compose -f deploy/docker-compose.dev.yml exec keycloak bash
```

```sh
K=/opt/keycloak/bin/kcadm.sh; C="--config /tmp/kcadm.config"
$K config credentials $C --server http://localhost:8080 --realm master --user admin --password admin
CID=$($K get clients $C -r alinha -q clientId=bff --fields id --format csv --noquotes)
$K update "clients/$CID" $C -r alinha -s directAccessGrantsEnabled=true
USER_ID=$($K get users $C -r alinha -q username=rui.santos@compagueda.pt -q exact=true --fields id --format csv --noquotes)
$K update "users/$USER_ID" $C -r alinha -s 'requiredActions=[]'
rm -f /tmp/kcadm.config
```

`USER_ID`, not `UID`: bash keeps `UID` read-only, so the assignment silently fails and the next line updates the wrong
object.

The client must stay `bff`: it is the only one with the `alinha-api` audience mapper, and the backend validates that
audience (`backend/app/src/main/resources/application.yml`). The equivalent clicks in the admin console
(`http://localhost:8180`, `admin`/`admin`) are *Clients → bff → Direct access grants* and *Users → Rui → Required
user actions → remove "Configurar OTP"*. A container recreate re-imports the realm and undoes both, so put the dev realm
back when the run is over:

```bash
docker compose -f deploy/docker-compose.dev.yml up -d --force-recreate keycloak
```

## 3. Run it

```bash
docker run --rm -v "$PWD/perf:/perf" --network host \
  -e PERF_CLIENT_SECRET=dev-bff-secret -e PERF_PASSWORD=alinha-dev-1 \
  grafana/k6 run /perf/k6/smoke.js
```

`--network host` is what lets the container reach `:8080` and `:8180` on the host. **On macOS**, run k6 on the host
instead (`brew install k6 && PERF_CLIENT_SECRET=dev-bff-secret PERF_PASSWORD=alinha-dev-1 k6 run perf/k6/smoke.js`): the
dev Keycloak builds the token's `iss` from the host the
grant was requested on, so a token asked for over `host.docker.internal` names an issuer the backend does not accept
and every request is a 401. On the host, the issuer is `http://localhost:8180/...`, which is the one it validates.

Every setting is an environment variable (`-e NAME=value`). The two credentials have no default in the script, which
never holds a secret; their dev values are in this table:

| Variable | Default | Meaning |
|---|---|---|
| `PERF_BASE_URL` | `http://localhost:8080` | backend |
| `PERF_TOKEN_URL` | `http://localhost:8180/realms/alinha/protocol/openid-connect/token` | Keycloak token endpoint |
| `PERF_CLIENT_ID` | `bff` | Keycloak client (the `alinha-api` audience) |
| `PERF_CLIENT_SECRET` | **required**, no default | its secret: `dev-bff-secret` (`BFF_CLIENT_SECRET` in `deploy/openbao/init.sh`) |
| `PERF_USER` | `rui.santos@compagueda.pt` | Rui Santos, realm role `responsible` |
| `PERF_PASSWORD` | **required**, no default | Rui's password: `alinha-dev-1` (`deploy/keycloak/README.md`) |
| `PERF_TENANT` | `11111111-1111-4111-8111-111111111111` | Componentes Águeda, Rui's `tenant_id` |
| `PERF_ASSESSMENT_ID` | `de330000-0000-4000-8000-000000000001` | demo draft NIS2 assessment of that organization |
| `PERF_DURATION` | `1m` | how long the read load runs |

The token belongs to **Rui Santos (rui.santos@compagueda.pt)**, the Designated Officer of **Componentes Águeda**
(`11111111-1111-4111-8111-111111111111`). The tenant travels in `X-Alinha-Tenant` (ADR 0002); for a client user it
must be the one in the token or the request is a 403. `setup()` fails with the response body when Keycloak refuses the
grant or the tenant is wrong, so a misconfiguration never looks like a slow endpoint.

## What runs

| Scenario | Load | Requests |
|---|---|---|
| `reads` | 50 VUs, `PERF_DURATION`, one second of think time per loop | `GET /internal/me`, `/api/organization/summary`, `/api/assessment/assessments?page=0&pageSize=20`, `/api/risk-assets/assets?page=0&pageSize=20`, `/api/dashboard-reports/summary`, `/api/notifications/unread-count` |
| `submit` | 1 iteration, starts 5 s into the read load | `POST /api/assessment/assessments/{id}/submit` |

The session read is `/internal/me` rather than `/api/me`: `/api/me` is answered by the BFF from its cookie session,
and this script talks to the backend with a bearer token, the way the BFF does (`MeService`). Load therefore excludes
the BFF hop — the numbers are the application's own latency. Reads are the endpoints a page load hits and none of them
writes anything.

The submit does write, and submitting is one-shot (`draft` → `evaluated`), so the script reuses the same assessment
id and cannot submit it twice: a second run is refused with `409 ASSESSMENT_NOT_EDITABLE`. **Reset before each run**
and restart the app:

```bash
./scripts/reset-demo.sh            # demo tenants back to the seed; restart SPRING_PROFILES_ACTIVE=demo
```

`setup()` warns when the assessment is no longer a draft, and the `checks{kind:submit}` threshold fails the run so a
refused submit is never reported as a good number. The single submit is measured while the 50 read users are running,
which is the NFR16 situation; a real submit per concurrent user would need one draft assessment per tenant, which the
demo data does not have.

The access token lives 300 s (`accessTokenLifespan` in the realm), so keep `PERF_DURATION` under five minutes.

## Reading the results

k6 prints a summary line per metric, a line per thresholded tag, and the threshold block at the end (the values
depend on the machine; there is no count here on purpose):

```
http_req_duration........................: avg=… min=… med=… max=… p(90)=… p(95)=…
  { kind:read }..........................: avg=… … p(95)=…
  { kind:submit }........................: avg=… … p(95)=…

✓ http_req_duration{kind:read}: p(95)<500
✓ http_req_duration{kind:submit}: p(95)<2000
✓ checks{kind:submit}: rate==1
✓ checks{kind:read}: rate>0.99
```

- `http_req_duration{kind:read}` covers every read request, all six endpoints together, over the whole run. **Pass =
  p(95) below 500 ms.**
- `http_req_duration{kind:submit}` is the submit. **Pass = p(95) below 2000 ms.**
- `checks{kind:submit}` must be `1/1`; a refused submit (409, 422) turns the run red instead of producing a fast
  number for a request that did nothing.
- `checks{kind:read}` (`GET … is 200` per endpoint) must stay above `0.99`: a 401/403/500 answers fast, so without
  this threshold a wall of failures would pass the latency ones and exit 0.
- A failed threshold makes k6 exit with status `99`, which is what a CI job or a human should look at.

Copy the `{ kind:read }` and `{ kind:submit }` p95 values into [`results.md`](results.md), with the machine and the
commit. Do not put an estimate there: a row without a run is a row without numbers.

## Checking the script without running a load test

```bash
docker run --rm -v "$PWD/perf:/perf" grafana/k6 inspect /perf/k6/smoke.js
```

It parses the script and prints the resolved options (scenarios, thresholds) as JSON. A parse error exits non-zero.
