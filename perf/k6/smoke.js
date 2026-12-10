// NFR16 performance smoke test: 50 concurrent users on the main read endpoints, plus one assessment submit under
// that same load. Run it through `perf/README.md`; the dev defaults below are the credentials in the dev realm.
// Every request carries `kind: read|submit`, which is what the thresholds select on.
import http from 'k6/http';
import { check, sleep } from 'k6';

const BASE_URL = __ENV.PERF_BASE_URL || 'http://localhost:8080';
const TOKEN_URL = __ENV.PERF_TOKEN_URL || 'http://localhost:8180/realms/alinha/protocol/openid-connect/token';

// Dev realm values (deploy/keycloak/alinha-realm.json, deploy/openbao/init.sh). Never a real credential.
const CLIENT_ID = __ENV.PERF_CLIENT_ID || 'bff';
const CLIENT_SECRET = __ENV.PERF_CLIENT_SECRET || 'dev-bff-secret';
const USERNAME = __ENV.PERF_USER || 'rui.santos@compagueda.pt';
const PASSWORD = __ENV.PERF_PASSWORD || 'alinha-dev-1';

// Rui's own organization (Componentes Águeda): the tenant from the token, sent explicitly as ADR 0002 allows.
const TENANT = __ENV.PERF_TENANT || '11111111-1111-4111-8111-111111111111';
// The demo profile's answered draft NIS2 assessment (backend/app/src/main/resources/db/demo/R__demo_assessment.sql).
const ASSESSMENT_ID = __ENV.PERF_ASSESSMENT_ID || 'de330000-0000-4000-8000-000000000001';

export const options = {
  scenarios: {
    reads: {
      executor: 'constant-vus',
      vus: 50,
      duration: __ENV.PERF_DURATION || '1m',
      exec: 'reads',
      tags: { kind: 'read' },
    },
    // Submitting is one-shot (draft -> evaluated), so one iteration only, started once the read load is warm.
    // A second run needs the demo data back: ./scripts/reset-demo.sh and restart the app.
    submit: {
      executor: 'per-vu-iterations',
      vus: 1,
      iterations: 1,
      startTime: '5s',
      exec: 'submit',
      tags: { kind: 'submit' },
    },
  },
  thresholds: {
    'http_req_duration{kind:read}': ['p(95)<500'],
    'http_req_duration{kind:submit}': ['p(95)<2000'],
    // One submit per run: if it is refused (409 after an earlier run, 422 unanswered questions) NFR16 is unmeasured.
    'checks{kind:submit}': ['rate==1'],
    // A failed read answers fast; without this a wall of 401/403/500 would pass the latency thresholds.
    'checks{kind:read}': ['rate>0.99'],
  },
};

/**
 * The endpoints a page load hits; no request here writes anything. `/api/me` is the BFF's own (cookie session), so
 * the equivalent on this side of the BFF is `/internal/me`, which the BFF calls for it on every page load.
 */
const READS = [
  '/internal/me',
  '/api/organization/summary',
  '/api/assessment/assessments?page=0&pageSize=20',
  '/api/risk-assets/assets?page=0&pageSize=20',
  '/api/dashboard-reports/summary',
  '/api/notifications/unread-count',
];

export function setup() {
  const res = http.post(
    TOKEN_URL,
    {
      grant_type: 'password',
      client_id: CLIENT_ID,
      client_secret: CLIENT_SECRET,
      username: USERNAME,
      password: PASSWORD,
    },
    { tags: { kind: 'setup' } },
  );
  if (res.status !== 200) {
    throw new Error(
      `Keycloak refused the password grant for ${USERNAME} with client ${CLIENT_ID} (${res.status}): ${res.body}. ` +
        'See the Keycloak one-time setup in perf/README.md.',
    );
  }

  const headers = { Authorization: `Bearer ${res.json('access_token')}`, 'X-Alinha-Tenant': TENANT };

  const probe = http.get(`${BASE_URL}/api/organization/summary`, { headers, tags: { kind: 'setup' } });
  if (probe.status !== 200) {
    throw new Error(
      `GET /api/organization/summary answered ${probe.status} with tenant ${TENANT}: ${probe.body}. See perf/README.md.`,
    );
  }

  const assessment = http.get(`${BASE_URL}/api/assessment/assessments/${ASSESSMENT_ID}`, {
    headers,
    tags: { kind: 'setup' },
  });
  if (assessment.status !== 200) {
    throw new Error(
      `Assessment ${ASSESSMENT_ID} answered ${assessment.status}: ${assessment.body}. ` +
        'Set PERF_ASSESSMENT_ID to a draft assessment of this organization (perf/README.md).',
    );
  }
  if (assessment.json('status') !== 'draft') {
    console.warn(
      `Assessment ${ASSESSMENT_ID} is ${assessment.json('status')}, not a draft: the submit will be refused (409). ` +
        'Run ./scripts/reset-demo.sh, restart the app, then run this again.',
    );
  }

  return { headers };
}

export function reads(data) {
  for (const path of READS) {
    const res = http.get(BASE_URL + path, { headers: data.headers, tags: { kind: 'read' } });
    check(res, { [`GET ${path} is 200`]: (r) => r.status === 200 }, { kind: 'read' });
  }
  // A user reads the page before asking for the next one.
  sleep(1);
}

export function submit(data) {
  const res = http.post(`${BASE_URL}/api/assessment/assessments/${ASSESSMENT_ID}/submit`, null, {
    headers: data.headers,
    tags: { kind: 'submit' },
  });
  check(res, { 'POST submit is 200': (r) => r.status === 200 }, { kind: 'submit' });
}
