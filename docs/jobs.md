# Background jobs (RNF02)

The core sends background work (evidence collection, ...) to the Python workers. No job is lost if a component
fails: the job is written to an **outbox in the caller's transaction**, and a relay publishes it to **Redis Streams**.

```
plugin @Transactional ──dispatch()──▶ core.job_outbox (pending) ──commit──▶ OutboxRelay ──XADD──▶ alinha:jobs:<type>:v<n>
                                                                                                         │
plugin event listener         ◀── JobCompleted / JobFailed ◀── core ◀── alinha:jobs:results ◀── worker
```

## Dispatching a job

```kotlin
@Transactional
fun startCollection(...) {
    // ... business write + auditTrail.record(...)
    jobs.dispatch(
        JobRequest(
            type = "evidence.collect",
            payload = mapOf("provider" to "code-repository", "connectionRef" to "providers/code-repository", "scope" to scope),
            requestedBy = "code-repository",         // your plugin id
            idempotencyKey = "collect:$assessmentId", // optional
        ),
    )
}
```

- `dispatch` must run **inside a transaction** (`MANDATORY`). The job commits or rolls back with your write.
- Pass only the type-specific fields. The core adds `jobId`, `type`, `tenantId` (from `TenantContext`, never
  from you) and `requestedAt`, then validates the whole envelope against
  `contracts/jobs/<type with dots as dashes>.v<version>.schema.json`. An invalid envelope (or a payload value that is
  not JSON) throws `IllegalArgumentException` before anything is written. It does not mark your transaction rollback-only: let it
  propagate to roll back, or catch it and your own write still commits. Because dots become dashes, `a-b.c` and
  `a.b-c` would share one contract file, so the contract must set `properties.type.const` to its type; a dispatch
  whose type does not match it throws.
- `idempotencyKey`: the same `(tenant, type, requestedBy, key)` returns the **existing** jobId and writes nothing.
  Keys are per plugin: another plugin that uses the same key gets its own job. The payload of
  the second call is ignored, but it is still validated first (an invalid one throws). The contract `version` is not
  part of the key: a retry after a v1 → v2 upgrade gets the v1 job back instead of running the same work twice.
  The key never expires while the row exists (until retention, #87), **even if that job is `dead` or `failed`**: put
  something in the key that changes when you really want a new job (e.g. `collect:<assessmentId>:<runId>`).
  **Deduplication is only guaranteed within `retention.finished-after`** (default 90 days after the job finished):
  retention deletes the row and its key, so a retry after that runs the job again. Do not use the key as a permanent
  "done once" guarantee; keep that state in your own schema.
- Every new job is audited (`job.dispatched`) in the same transaction.
- Never put credentials in the payload: use `connectionRef` (OpenBao, `TenantSecretStore`).

## Credentials for a collector (`connectionRef`)

A provider plugin stores the tenant's credential with `TenantSecretStore.put("<provider id>", ...)`, which writes
`secret/tenants/<tenantId>/providers/<provider id>` in OpenBao. The job only names it:

- `connectionRef` is exactly `providers/<provider id>`, the same id as the envelope's `provider`.
- The worker reads the secret with `alinha_job_consumer.credentials.provider_secret(envelope)`. It builds the OpenBao
  path **itself** from the envelope's `tenantId` (stamped by the core) and `provider`, and only uses `connectionRef`
  to check that it matches. Any other value is refused (`invalid_connection_ref`, not retryable), so a payload
  cannot point a collector at another tenant's or another provider's secret.
- The worker's OpenBao token (`alinha-worker` policy) can only **read** `secret/data/tenants/+/providers/+` and
  `secret/data/providers/+`. It cannot write, list or read anything else.
- A credential that is the same for every tenant and belongs to the platform, such as a GitHub App's id and private
  key, is read with `credentials.platform_secret(provider)` from `secret/providers/<provider id>` (written by the
  deploy's `openbao-seed`, never by the app). Missing: `provider_not_configured`, not retryable.
- Both readers only answer for the job the consumer is running in that thread (`credentials.job_scope`): its own
  tenant and its own provider. Anything else, or a call from a thread the collector started itself, is refused
  with `invalid_connection_ref`. This stops a collector bug from reading another tenant's or another provider's
  secret. It is not a sandbox: collectors run in the worker's process, so only install reviewed provider packages.
- The credential never goes into the payload, the result, the logs or an error message.
  As a backstop only, the consumer replaces a `CollectorError` message that contains a credential it read (or looks
  like one: `ghs_…`, `Bearer …`, a private key, `?token=`) with a generic one; the code is kept. A collector that
  mints a token itself (an installation or OAuth token) passes it to `credentials.remember_secret(token)` so it is
  caught too; a minted token it does not register and that has no known shape is not. Any other exception always
  gets the generic message.
- A provider without credentials (external-surface) still sends `providers/<provider id>` (the contract requires the
  field) and simply does not call `provider_secret`.

## Job states (`core.job_outbox.status`)

| Status | Meaning |
|---|---|
| `pending` | waiting for the relay (`next_attempt_at`); also after a `retryable` failure, with `attempt + 1` |
| `published` | on the stream, waiting for the worker's result |
| `completed` | the worker finished it; `JobCompleted` is emitted, the result is in `JobResults.find` |
| `failed` | the worker failed it for good (not `retryable`, or no attempts left); `JobFailed` carries the worker's error |
| `dead` | publishing one attempt failed `max-publish-failures` times for a reason other than Redis (see Relay); `JobFailed` (`publish_failed`) is emitted |

## Relay

- Every `alinha.jobs.relay.poll-interval-ms`, the relay publishes up to `batch-size` due jobs, **each in its own
  transaction**: `select … where status = 'pending' and next_attempt_at <= now() for update skip locked limit 1`,
  `XADD`, mark `published`, commit. Several app instances never publish the same row.
- `XADD alinha:jobs:<type>:v<n>` with the fields `envelope` (JSON) and `attempt`. There is **no `MAXLEN`**:
  trimming by length also drops entries no worker has read yet, and the row already says `published`, so the job
  would be lost. Streams grow until acknowledged entries are trimmed (#87).
- If the publish fails, what happens depends on the error:
  - **Redis unavailable** (connection lost, timeout, or an error reply about Redis itself: `OOM`, `LOADING`, `BUSY`,
    `READONLY`, `MISCONF`, `MASTERDOWN`, `CLUSTERDOWN`, `TRYAGAIN`, `NOAUTH`, `NOREPLICAS`): the row stays `pending`, retried after
    `backoff-base`, and **no failure is counted**. The round stops and the other due jobs wait for the next one. However
    long the outage, no job dies because of it; the relay catches up when Redis is back. The error is kept in
    `last_error`.
  - **Redis refusing this job** (any other error reply, e.g. `WRONGTYPE`: the key holds another type; `NOPERM`: an
    ACL forbids it; `CROSSSLOT`/`MOVED` in a cluster; an envelope over `proto-max-bulk-len`): Redis is up, so this
    counts as a failure of the job, like the case below.
  - **Anything else** (a bug, an unexpected exception): `publish_failures + 1` and exponential backoff
    (`backoff-base` × 2ⁿ, at most `backoff-max`), and the relay goes on with the other due jobs. A row that
    always fails ends `dead`.
- A row lock is held only while its own `XADD` runs, so at most one Redis timeout. The results consumer, which waits
  on that lock (see below), never waits for a whole batch.
- **At-least-once**: a crash after `XADD` but before the row is marked `published` publishes the job again.
- Once a row is `published`, the job lives only in Redis. Redis must keep its data across restarts and crashes
  (AOF with `appendfsync always`, as in `deploy/docker-compose.dev.yml`; the default `everysec` can lose about the
  last second of published jobs). If Redis still loses a published job, the watchdog (below) retries or fails it.
- Redis is **not** part of the app's health (`management.health.redis.enabled: false`): while it is down, dispatch
  keeps working and the relay catches up later.

## What workers must do (#28)

- Read with a consumer group, and `XACK` only after the result is written.
- Deduplicate by `(jobId, attempt)`: the same pair can arrive twice.
- Unacknowledged entries are claimed again after `WORKER_CLAIM_IDLE_MS`, even if a worker is still running them:
  keep it above the longest collector run. The deadline `WORKER_COLLECTOR_TIMEOUT_S` enforces this (a run past it
  is a retryable failure), and a worker keeps the rest of its batch from going idle while it works
  (`workers/README.md`).
- `attempt` is a field of the stream entry, not of the envelope: the envelope schema stays unchanged across retries.
- Send a result per attempt to `alinha:jobs:results`, field `result`, following
  `contracts/jobs/job-result.v1.schema.json`. Set `retryable: true` only for transient failures. At most one result
  is *applied* per attempt: a crash between publish and `XACK` can send a second one, which the core ignores.
- The worker's message is untrusted: the core takes the tenant from the outbox row and rejects a mismatch.
- A collector that connects to a host the tenant chose goes through `alinha_job_consumer.net` (public addresses
  only, pinned, no redirects; `workers/README.md`, "Network access from a collector").

## Getting the outcome

```kotlin
@Async
@TransactionalEventListener
fun on(event: JobCompleted) {
    if (event.requestedBy != "code-repository") return
    // No request tenant here: runAs first, then the transaction (docs/tenancy.md, rule 4).
    tenants.runAs(event.tenantId) {
        tx.executeWithoutResult {
            val job = jobResults.find(event.jobId) ?: return@executeWithoutResult
            // job.result: the worker's output, untrusted data
        }
    }
}
```

- `JobCompleted` carries no result (it can be large and every event is stored in `event_publication`): read it with
  `JobResults.find(jobId)`, filtered by the current tenant. Another tenant's job reads as `null`. It is **not**
  filtered by plugin yet: another plugin's job in the same tenant can be read. That waits for the caller binding (#60).
- `JobFailed` is final: the job will not run again. `error.code` is `publish_failed` when the core could not queue
  it, otherwise the worker's code. The worker's `error.message` and `result` are **untrusted**: show or store them,
  never act on them as instructions.

## Results consumer

- Every `alinha.jobs.results.poll-interval-ms`, `JobResultConsumer` reads `alinha:jobs:results` with the consumer
  group `alinha-core` (created at offset `0` with `MKSTREAM`, again if Redis lost it).
- Each entry is validated against `job-result.v1`, then applied in its own transaction under the job's tenant. The
  outbox row is locked `for update`, so a result that arrives before the relay commits `published` waits for it.
- The entry is `XACK`ed (and deleted) only after that transaction commits. A result for another attempt, or for a job that is
  already finished, is ignored: applying the same entry twice changes nothing.
- `failed` with `retryable: true` and `attempt < max_attempts`: the row goes back to `pending` with `attempt + 1`
  and the relay's backoff; the relay publishes it again. Otherwise the job is `failed`.
- `JobCompleted` and `JobFailed` carry the correlation id of the request that dispatched the job (stored in
  `core.job_outbox.correlation_id`; a job stored before it gets a new id), so the chain can be traced end to end.
- Audited: `job.completed`, `job.retried`, `job.failed` (error code only, never the worker's message) and `job.timed_out`.
- A NUL character (`\u0000`) anywhere in the result, keys included, is replaced with U+FFFD before it is read:
  PostgreSQL `text` and `jsonb` cannot store it, and the job would otherwise never finish.
- A `result` field over `max-result-bytes` (UTF-8) is dead-lettered **without** that field (`reason` says why),
  before it is parsed, on every path (including the `max-deliveries` and `max-total-deliveries` caps): it would otherwise be stored as is in `core.job_outbox`. Its job is failed at once with
  `JobError.RESULT_TOO_LARGE` (`result_too_large`, `JobFailed` emitted), provided the entry's top-level
  `jobId`, `type`, `version`, `tenantId` and `attempt` are readable and match an open job at that attempt. They are
  read in any order with a streaming parser that skips nested values (the payload is never built in memory) and stops
  once all five are found; a worker that writes them first keeps the read short, one that writes them after `result`
  makes the core scan past it. Otherwise the watchdog fails the job on timeout. Workers must keep `result` under the limit (1 MiB by default).
- **Dead letters** go to `alinha:jobs:results:dead`, with the original fields plus `sourceId` and `reason`: an entry
  that is not valid JSON or does not match the contract, names an unknown job, or whose `tenantId`, `type` or
  `version` disagree with the outbox row. The job itself is not changed (it stays `published`, and the watchdog retries or fails it on timeout).
- **Watchdog** (`JobWatchdog`, alinha#86): every `watchdog.poll-interval-ms` it looks for jobs `published` for longer
  than their type's timeout (`timeouts.<type>`, else `watchdog.default-timeout`): the worker died after taking the job, or
  its result was lost. With attempts left the job goes back to `pending` with `attempt + 1` and the relay's backoff,
  like a retryable failure; on the last attempt it is `failed` with `JobError.TIMEOUT` (`timeout`) and `JobFailed` is
  emitted. Audited as `job.timed_out` (`outcome`: `retried` or `failed`), inside `runAs(tenant)`. A result that arrives
  later is ignored: its attempt is no longer the job's, or the job is finished. Set the default above the longest
  a worker may run, or a slow job runs twice.
- **Retention** (`JobRetention`, alinha#87): every `retention.poll-interval-ms` finished jobs (`completed`, `failed`,
  and `dead` once its `JobFailed` went out) older than `retention.finished-after` are deleted in batches, and entries
  older than `retention.dead-letters-after` leave `alinha:jobs:results:dead`. The audit trail keeps the history of a
  deleted job; `JobResults.find` answers null for it. Jobs in flight, and a `dead` job whose `JobFailed` has not been
  emitted, are never deleted. The runtime role has `DELETE` on the outbox for this.
- **Metrics** and the `jobsOutbox` health check: see [Monitoring](#monitoring-87). Not trimmed yet: the job streams
  `alinha:jobs:<type>:v<n>` (needs the worker group, #28).
- **Recovery**: each round first claims entries left unacknowledged for `claim-min-idle` (an instance died, or the
  database was down while applying them), with `XPENDING` + `XCLAIM`.
- **Attempts**: `max-deliveries` counts the times the core actually tried to apply an entry, kept in the hash
  `alinha:jobs:results:attempts` (field = entry id, removed on `XACK`). It is not the stream's delivery count:
  `XCLAIM`/`XREADGROUP` add a delivery to every entry of a batch, including the ones a round stops before. An
  attempt is counted before applying, so an instance that dies mid-apply still uses one up.
- **Giving up**: an entry with `max-deliveries` attempts, or delivered `max-total-deliveries` times whatever happened
  (attempts given back included), is dead-lettered. If it is a valid result for its job's current attempt, the job
  is also failed with `JobError.RESULT_NOT_APPLIED`: `JobFailed` is emitted and `JobResults.find` returns that error
  (the entry's content is not stored).
  `max-total-deliveries` is the outage budget: it only matters when attempts keep being given back.
- Redis down: the round returns, nothing is lost; unacknowledged entries are delivered again later.
- Database down: the probe is a write (`update core.job_outbox … where false`), so a read-only standby or
  `default_transaction_read_only` counts as down too, where `select 1` would pass. A round starts only when the probe
  succeeds. When applying an entry fails, the probe runs again: if it fails, the attempt is given back and the round
  stops. The entry's own error is never trusted for this (a poison entry could raise an outage SQLState itself), so
  a failure while the probe passes counts as an attempt. A full data disk (SQLState 53100) passes the probe and
  counts as attempts; `max-deliveries` then dead-letters the result and fails the job.
- Every entry is deleted (`XDEL`) right after its `XACK`: the outcome is in the outbox row, and a result may hold
  collected evidence. The dead-letter stream is not trimmed yet (#87). Each app start uses a new consumer name
  unless `results.consumer-name` is set; old names stay in the group with nothing pending.

## Monitoring (#87)

- Gauges (`JobMetrics`, Micrometer): `alinha.jobs{status=pending|published|dead}`, `alinha.jobs.publish.failing`
  (pending jobs whose publish has failed) and `alinha.jobs.pending.oldest.age` (seconds since the oldest pending job
  was created; it grows while Redis is down). Alert on `alinha.jobs{status=dead} > 0` and on the age above
  `monitoring.max-pending-age` (10 min by default, the same threshold as the health check). One query (`queueStats()`, served by `job_outbox_stats_idx` without reading finished rows) answers every
  gauge and the health check, cached for 5 s; a failed read is kept for those 5 s too, so a database outage is not
  queried again on every gauge.
- `/actuator/health` has `jobsOutbox`: DOWN when the oldest pending job is older than `monitoring.max-pending-age`,
  UNKNOWN when the outbox cannot be read. The age comes from `created_at`: `next_attempt_at` moves forward on every
  failed publish, so it would never show an outage.
- `jobsOutbox` is **excluded from the `runtime` health group** (`management.endpoint.health.group.runtime.exclude` in
  `application.yml`), which the container healthcheck reads. That exclusion is what stops the container from
  restart-looping while Redis is down: a restart does not bring Redis back, and the jobs wait safely in the outbox.
  Keep it there if the group changes.
- Its consumer is the **`jobs` health group**: `/actuator/health/jobs` (no login, like every health group) returns 503
  while `jobsOutbox` is DOWN. Point the uptime monitor or alerting at it, not at the container healthcheck. The
  gauges above say the same for Prometheus/Grafana.
- Not done yet: trimming the job streams once the worker group acknowledged them (`XTRIM MINID`).

## Configuration (`alinha.jobs.*`)

| Property | Default | |
|---|---|---|
| `relay.enabled` | `true` | also turns off the `JobFailed` notifier for dead jobs; `false` in tests that drive both by hand |
| `relay.poll-interval-ms` | `1000` | |
| `relay.batch-size` | `50` | |
| `relay.max-publish-failures` | `10` | non-Redis failures, then `dead` |
| `relay.backoff-base` / `relay.backoff-max` | `2s` / `5m` | `backoff-base` is also the retry delay while Redis is down |
| `results.enabled` | `true` | `false` in tests that drive `consumeOnce()` by hand |
| `results.poll-interval-ms` / `results.batch-size` | `1000` / `50` | |
| `results.claim-min-idle` | `1m` | unacknowledged for this long = claimed again |
| `results.max-deliveries` | `5` | attempts that reached a database taking writes, then dead-lettered and the job failed |
| `results.max-total-deliveries` | `100` | deliveries of one entry whatever happened (outage budget), then the same |
| `results.consumer-name` | random per start | |
| `results.max-result-bytes` | `1048576` | larger `result` fields are dead-lettered without the payload |
| `watchdog.enabled` | `true` | `false` in tests that call `checkOnce()` by hand |
| `watchdog.poll-interval-ms` / `watchdog.batch-size` | `30000` / `50` | |
| `watchdog.default-timeout` | `30m` | how long a `published` job may wait for its result |
| `monitoring.max-pending-age` | `10m` | `/actuator/health` `jobsOutbox` is DOWN when the oldest pending job is older |
| `retention.enabled` | `true` | `false` in tests that call `purgeOnce()` by hand |
| `retention.poll-interval-ms` / `retention.batch-size` | `3600000` / `500` | |
| `retention.finished-after` | `90d` | finished jobs older than this are deleted, with their idempotency keys: dispatching the same key later creates a new job |
| `retention.dead-letters-after` | `30d` | older entries of the results dead-letter stream are removed |
| `timeouts.<type>` | none | per-type timeout. A name with dots needs brackets: `alinha.jobs.timeouts[evidence.collect]=2h` (in YAML, `"[evidence.collect]": 2h`) |
| `default-max-attempts` | `3` | worker attempts per job |

Redis: `spring.data.redis.host/port` (`REDIS_HOST`/`REDIS_PORT`), with command and connect timeouts of `2s`,
because the relay holds a row lock while it publishes.
