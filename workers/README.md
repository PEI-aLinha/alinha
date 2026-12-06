# Worker runtime (Python, separate process)

- `job_consumer/` — reads jobs from Redis Streams (`contracts/jobs/`) and dispatches them to the right collector. **MVP.**
- `document_sandbox/` — analyses uploaded files, no network, allowed file types only (RNF10). **Post-MVP.**

Provider **collectors** do NOT live here: they are in each provider's own repo
(`plugins/provider/<id>/worker/`) and are installed into the runtime as Python packages.

## Running the job consumer

```bash
pip install -e "workers/job_consumer[test]"
REDIS_URL=redis://localhost:6379/0 alinha-job-consumer
```

Requires Redis 7 or later (`XAUTOCLAIM` returns three values from 7.0).

The job and result formats, retry rules and dedupe keys are in `docs/jobs.md`; this file only covers how to run
the consumer.

| Variable | Default | Meaning |
|---|---|---|
| `REDIS_URL` | `redis://localhost:6379/0` | Streams backend |
| `WORKER_JOB_TYPES` | `evidence.collect:1` | `type:version`, comma-separated; stream is `alinha:jobs:<type>:v<n>` |
| `WORKER_GROUP` | `alinha-workers` | Consumer group per stream |
| `WORKER_NAME` | hostname | Consumer name inside the group |
| `WORKER_BLOCK_MS` | `5000` | `XREADGROUP` block time |
| `WORKER_BATCH` | `10` | Entries per read and per claim |
| `WORKER_CLAIM_IDLE_MS` | `60000` | Claim entries a crashed worker left pending; must be larger than the longest collector run (below) |
| `WORKER_COLLECTOR_TIMEOUT_S` | `50` | Deadline for one collector run; a run past it publishes a retryable `transient_error`. Must be below `WORKER_CLAIM_IDLE_MS` (checked at startup) |
| `WORKER_COLLECTOR_THREADS` | `4` | Threads for collectors, in one pool. A collector past its deadline keeps its thread until it returns; when all threads are held that way, new jobs get a retryable `transient_error` without running (#125) |
| `WORKER_DEDUPE_TTL_S` | `86400` | TTL of the `(jobId, attempt)` dedupe key |
| `WORKER_MAX_DELIVERIES` | `3` | Deliveries of one entry that may fail unexpectedly; the next one publishes a non-retryable `too_many_deliveries` result |
| `BAO_ADDR`, `BAO_TOKEN` | unset | OpenBao address and the worker's read-only token, for collectors that need credentials |
| `CONTRACTS_DIR` | repo `contracts/jobs`, else `/app/contracts/jobs` | Where the JSON Schemas live |

`XAUTOCLAIM` cannot tell a crashed worker from a slow one: an entry still running after `WORKER_CLAIM_IDLE_MS` is
taken over and the collector runs a second time. Set it above the longest collector run; `WORKER_COLLECTOR_TIMEOUT_S`
enforces that, and before each entry of a batch the worker resets the idle time of the entries still waiting their
turn (`XCLAIM ... JUSTID`), so they are not claimed while it runs the earlier ones. A timed-out collector keeps
running in a background thread until it returns; the worker moves on. If a run does happen
twice, the core applies only the first result for a `(jobId, attempt)` and ignores the other (docs/jobs.md,
"Results consumer").

Image: `docker build -f workers/job_consumer/Dockerfile .` from the repo root.

## Python dependencies

Each Python part pins its dependencies in its own way:

| Part | Declared in | Pinned in | CI check that the pins are current |
|---|---|---|---|
| Job consumer (image and tests) | `workers/job_consumer/pyproject.toml` | `uv.lock`, exported to the hashed `requirements.txt` and `requirements-test.txt` | `scripts/check-worker-requirements.sh` |
| Provider workers in the image | `plugins/provider/<id>/worker/pyproject.toml` | hashed `workers/job_consumer/requirements-providers.txt` | the same script |
| Provider workers' tests (plugin CI) | `worker/requirements-test.in` in the plugin, plus `.github/plugin-ci/worker-requirements-test.in` | hashed `requirements-test.txt` next to each (`uv pip compile`, command in the file) | none |
| AI Service | `ai-service/pyproject.toml` | `ai-service/uv.lock` | `uv sync --locked` |

A `uv.lock` inside a provider's worker is not read by CI or by the image.

After changing a consumer or provider worker dependency, or moving a provider pointer that changes one, run
`./scripts/check-worker-requirements.sh --write` (needs `uv`) and commit the files with the change.

## Installing a provider collector

A provider's worker package registers one callable in the `alinha.collectors` entry-point group, keyed by its
provider id:

```toml
[project.entry-points."alinha.collectors"]
code-repository = "alinha_coderepository.collector:collect"
```

`collect(envelope) -> dict` receives the validated job envelope and returns the type-specific `result` object.
Raise `alinha_job_consumer.collectors.TransientError` for a failure worth retrying (timeout, 5xx, connection
reset), and `CollectorError(code, message)` for an expected final failure the core may show (`invalid_credentials`);
its code and message go into the result as they are, so never put a credential or provider text in them. Any other
exception is a final, generic `collector_error`.

A collector that needs the tenant's credential calls `alinha_job_consumer.credentials.provider_secret(envelope)`
(reads OpenBao with `BAO_ADDR` and `BAO_TOKEN`, the `alinha-worker` policy). See docs/jobs.md, "Credentials for a
collector". A credential of the provider itself, the same for every tenant (a GitHub App key), comes from
`credentials.platform_secret(provider)`.

A provider that is not installed produces a non-retryable `unknown_provider` result instead of crashing the worker.

## Network access from a collector

A collector that connects to an address the tenant chose (a self-managed server, the organisation's own domain)
uses `alinha_job_consumer.net`, never urllib or http.client directly:

- `public_addresses(host, port)` resolves the host once and raises `CollectorError("host_not_allowed")` unless every
  address is a public internet address, so a tenant cannot point the platform at its own network (SSRF). It returns
  them all, IPv4 first; `public_address` returns only the first;
- `pinned_https_get`, `pinned_http_location` and `tls_handshake` connect to those checked addresses, trying each in
  turn until one answers (a dual-stack host with one address down still works), with TLS verified against the host
  name (no second DNS lookup, so no DNS rebinding), never follow redirects and cap the body;
- each connection attempt takes at most `min(timeout, time left)`, all of them together at most `deadline`; once
  connected, the handshake, request and answer together take at most `deadline` (default twice `timeout`), so a host
  that trickles its answer cannot hold the worker. The DNS
  lookup uses the system resolver's timeouts: put your own budget around the whole run;
- an answer that would be the same on a retry raises `CollectorError`: `host_not_allowed`, `host_not_found`,
  `response_too_large`. Other network failures raise `TransientError`. A refused TLS handshake or an invalid certificate is raised as
  `ssl.SSLError`: for a collector that checks a host, it is a finding, not a failure.

Send `user_agent(provider)` as the `User-Agent`, so the host's owner can tell who is asking.
