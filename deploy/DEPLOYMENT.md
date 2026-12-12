# Deployment

The production stack runs on a VM behind a reverse proxy that terminates TLS, and answers at
https://pei-alinha.duckdns.org. The VM is **aarch64**, so `publish.yml` builds `linux/arm64` images on GitHub's ARM runners.

```text
gh release create vX.Y.Z  ──►  publish.yml (GitHub runners)  ──►  ghcr.io/pei-alinha/alinha/<image>:X.Y.Z
                                                                          │
Actions → "Deploy to Production VM" → Run  ──►  deploy.yml (self-hosted runner on the VM)  ──►  docker compose up
```

| Piece | Where |
|---|---|
| Images | `deploy/Dockerfile.backend` (app, bff), `Dockerfile.web`, `Dockerfile.keycloak`, `workers/job_consumer/Dockerfile` |
| Stack | `deploy/docker-compose.prod.yml`, compose project `alinha-prod` |
| Secrets | GitHub environment `production` (required reviewers, `main` only). Nothing on the VM's disk. |
| Runner | `~/actions-runner-alinha` on the VM, labels `self-hosted,prod`, systemd service as `ubuntu` |
| Reverse proxy | Nginx on the VM (not in this repo), TLS for `pei-alinha.duckdns.org`; its Docker network is `PROXY_NETWORK` |

## How a request gets in

```text
browser ─► reverse proxy (TLS, PROXY_NETWORK) ─► web (alias alinha-web)
                                                    ├─ /                       shell (static)
                                                    ├─ /api/ /oauth2/ /login/oauth2/ /auth/ ─► bff ─► app
                                                    └─ /kc/  ─► keycloak   (/kc/admin and /kc/realms/master are 404)
```

- The reverse proxy only knows the alias `alinha-web` on the network `PROXY_NETWORK`; the `web` service joins that
  network with that alias, so the proxy needs no change when the stack is redeployed.
- The reverse proxy must send `X-Forwarded-For $remote_addr` (not `$proxy_add_x_forwarded_for`) in the
  `pei-alinha.duckdns.org` block, or a client can choose the address the BFF's rate limiter sees.
- The reverse proxy must wait at least 135 s for an answer on
  `/api/assessment/assessments/<id>/ai-suggestions` (`proxy_read_timeout 135s;`, or on the whole block). The
  consultant's request for AI roadmap suggestions waits for the AI within the request (the core's
  `alinha.ai-service.read-timeout`, 125 s), and `web` waits 135 s on that route. With Nginx's default 60 s, the
  browser gets a 504 while the core still stores the suggestion, and a retry calls the AI again.
- `web` trusts `X-Forwarded-For` only from `TRUSTED_PROXY_CIDR` (the proxy's network) and passes just
  the client address on. The app trusts it only from the BFF's fixed address (`172.31.0.10`).
- `web` sends the host of `ALINHA_PUBLIC_URL` upstream as `Host` and `X-Forwarded-Host`, whatever `Host` the client
  sent, so the BFF and Keycloak never build a URL from a client-chosen host.
- Keycloak runs under `/kc` with `KC_HOSTNAME=https://pei-alinha.duckdns.org/kc`, so tokens carry the public issuer.
  The BFF and the app fetch tokens and keys from `http://keycloak:8080/kc/...` inside the network.

## Release and deploy

1. Merge to `main` with CI green.
2. `gh release create vX.Y.Z --generate-notes` (the tag triggers `publish.yml`; wait for the 5 images).
3. If the release changes a policy (`deploy/openbao/*.hcl`) or adds an OpenBao token (e.g. `BAO_WORKER_TOKEN`),
   run `bootstrap.sh` on the VM first (**OpenBao**, "Changing a policy file"). Until then `openbao-seed` is refused
   (403) and the deploy fails, and the job consumer's collectors fail with `secrets_unavailable`.
4. Actions → **Deploy to Production VM** → Run workflow on `main`. Empty `image_tag` = latest release. A reviewer approves
   the `production` environment, then the runner pulls the images and runs `up -d --wait`.
5. If it fails, the job prints the last logs. **Get Production Logs** dumps the logs of every container at any time.

Only one of **Deploy**, **Get Production Logs** and **Clean** runs on the VM at a time (`concurrency: prod-vm`);
a second run waits for the first instead of starting halfway through its `up`.

**Rolling back** = running the deploy again with the previous version as `image_tag`. That works only if no Flyway
migration was added since that version: migrations are forward-only, and an older `app` refuses to start against
a schema it does not know (Flyway validation). If one was, roll forward instead: fix it in a new release.

**Which release production's database has seen.** Once the deploy job is over (success, failure or cancel), the
**Record the deployed release** job adds a GitHub deployment record: environment `production-release`, ref `vX.Y.Z`,
status `success` or `failure`. CI's `db-upgrade` job reads these records and checks that the databases of every
release attempted since the last successful one, and of the latest tag, upgrade to the PR. With no successful record
it fails. To record a release by hand (the first time, or if the record job itself failed), with the tag production
actually runs:

```bash
id=$(gh api -X POST repos/PEI-aLinha/alinha/deployments --jq .id --input - <<< '{"ref": "vX.Y.Z",
  "environment": "production-release", "auto_merge": false, "required_contexts": [], "production_environment": true}')
gh api -X POST repos/PEI-aLinha/alinha/deployments/$id/statuses -f state=success
```

**Rolling back a plugin pointer** (`git revert` of the pointer commit) fails the *Submodule pointers* check, which
refuses pointers that go backwards. In the same PR, add `pointer <submodule path> <full sha of the target commit>` to
`scripts/migration-exceptions.txt`, with the reason above it. The check prints the exact line. If the rollback also
takes migrations out, it lists them next: add those paths only after confirming that no database worth keeping has
applied them (otherwise roll forward). Delete the lines once the pointer has moved forward again.

Two checks guard a release (alinha#203):
- `publish.yml` runs `scripts/check-submodules.sh --release` before building: it fails, listing the commits, when a
  plugin pointer is behind its plugin's `main`. On pull requests the same condition is only a warning.
- `deploy.yml` runs `deploy/smoke-test.sh` against `ALINHA_PUBLIC_URL` after `up --wait`: `/` serves the shell,
  `/api/me` answers 401 (the BFF reaches the app) and `/kc/realms/alinha` answers 200. A failing smoke test fails the
  deploy job; roll back by running the workflow with the previous tag. A Playwright login with a demo account is not
  part of it.

## Secrets and variables (environment `production`)

Generate each secret with `openssl rand -hex 24` and set it with `gh secret set <NAME> --env production`.

| Secret | Used by |
|---|---|
| `POSTGRES_PASSWORD` | Postgres owner `alinha` (Flyway migrations) |
| `ALINHA_APP_DB_PASSWORD` | runtime role `alinha_app`: no superuser, owns nothing, cannot change `audit.audit_event`; the app reads it from OpenBao (`db.password`). `sh deploy/postgres/test-roles.sh` checks it (CI). The owner `alinha` is the image's bootstrap role, a superuser: only Flyway uses it |
| `KEYCLOAK_DB_PASSWORD` | Keycloak's database `keycloak` |
| `KEYCLOAK_ADMIN`, `KEYCLOAK_ADMIN_PASSWORD` | Keycloak bootstrap admin (console not public: `kcadm.sh` in the container, see below) |
| `BFF_CLIENT_SECRET` | client `bff` in the realm and the BFF |
| `KEYCLOAK_PROVISIONER_SECRET` | client `alinha-provisioner` in the realm and the app (through OpenBao) |
| `BAO_APP_TOKEN` | the app's OpenBao token |
| `BAO_SEED_TOKEN` | the `openbao-seed` job's token: can only write `secret/alinha/{app,ai-service,bff}` and `secret/providers/+` |
| `BAO_AI_TOKEN` | the AI Service's OpenBao token: can only read `secret/alinha/ai-service` |
| `AI_SERVICE_TOKEN` | shared secret the AI Gateway sends to the AI Service; the seed job writes it to `secret/alinha/app` (`ai-service.token`) and `secret/alinha/ai-service` (`service.token`) |
| `AUDIT_ANONYMISATION_PEPPER` | random, at least 16 characters (`openssl rand -hex 32`); keys the pseudonyms of audit actors older than a year (RNF15). The seed job writes it to `secret/alinha/app` (`audit.anonymisation-pepper`). **Set once and never change it** (docs/audit.md). Needed before the first deploy that includes it, or the deploy stops. It reaches Postgres as a bind parameter of `audit.anonymise_actors`, so **keep parameter logging off**: the `postgres:17` defaults do (`log_statement = none`, `log_min_duration_statement = -1`, `log_parameter_max_length_on_error = 0`, no `auto_explain`); if you turn any of them on, also set `log_parameter_max_length = 0` and `log_parameter_max_length_on_error = 0` for `alinha_app` (`ALTER ROLE alinha_app SET ...` as `alinha`) |
| `ALINHA_LLM_PROVIDER`, `ALINHA_LLM_MODEL` (variables) | the AI Service's adapter (`openai_compat`, `anthropic`, `anthropic_vertex`, `gemini_vertex`) and model; see "AI Service" |
| `ALINHA_LLM_BASE_URL`, `ALINHA_LLM_GCP_PROJECT`, `ALINHA_LLM_REGION` (variables) | with `openai_compat`: the base URL (an `EU_LLM_HOSTS` host); with Vertex: the Google project and an `EU_LLM_REGIONS` region |
| `ALINHA_LLM_API_KEY`, `ALINHA_GCP_SERVICE_ACCOUNT` (secrets) | the provider's API key (`openai_compat`) or the Google service account JSON (Vertex), written to OpenBao, never to the VM |
| `ALINHA_ASSISTANT_AGENT_ENABLED` (variable) | optional, default `false`: `true` lets the assistant look the company's data up with tools before it answers (`docs/ai-assistant.md`, "Tools"). Leave unset in production until it has been tried with the chosen model. The demo (`make demo`) has it on |
| `ALINHA_ASSISTANT_RETENTION`, `ALINHA_ASSISTANT_PORTFOLIO_RETENTION` (variables) | optional, default `180d`: conversations of the chat, and of the consultant's portfolio assistant (ADR 0029), without activity for this long are deleted (GDPR storage limitation). The runs are at `ALINHA_ASSISTANT_RETENTION_CRON` (`0 30 3 * * *`) and `ALINHA_ASSISTANT_PORTFOLIO_RETENTION_CRON` (`0 45 3 * * *`), Europe/Lisbon. Not set by `docker-compose.prod.yml`: add them under `app` only to change a default |
| `BAO_BFF_TOKEN` | the BFF's OpenBao token: can only read `secret/alinha/bff` (the Keycloak client secret `BFF_CLIENT_SECRET`, which `openbao-seed` writes there) |
| `BAO_WORKER_TOKEN` | the job consumer's OpenBao token: can only read `secret/tenants/+/providers/+` (provider credentials) and `secret/providers/+` |
| `ALINHA_GITHUB_APP_CLIENT_SECRET`, `ALINHA_GITHUB_APP_PRIVATE_KEY` | optional, the aLinha GitHub App (see "GitHub App" below) |
| `SMTP_USERNAME`, `SMTP_PASSWORD` | the SMTP relay's login (from the mail provider, not generated) |

The OpenBao **root token is not a secret here**: it stays with the operator (see OpenBao below).

Variables: `ALINHA_PUBLIC_URL=https://pei-alinha.duckdns.org`, `PROXY_NETWORK` (the reverse proxy's Docker network),
`TRUSTED_PROXY_CIDR` (that network's subnet, or the proxy's own `/32`), and the SMTP relay: `SMTP_HOST`, `SMTP_PORT`
(587, STARTTLS) and `SMTP_FROM` (the sender address, e.g. `no-reply@<domain>`). Keycloak and the app always
authenticate and require STARTTLS. The one exception is the variable `SMTP_STARTTLS=false`, which turns it off for both
when `SMTP_HOST` is a mail catcher without TLS on the same Docker network (a demo): no mail then reaches real people.
Keycloak reads it only when it first imports the realm; on an existing realm, change Realm settings → Email.

Compose refuses to start when any of them is missing (`${VAR:?}`), so an empty secret can never become a
placeholder in the imported realm. The GitHub App ones are the exception: optional, see below.

### GitHub App (code-repository, optional)

Clients can connect their GitHub organisation by installing the aLinha GitHub App instead of pasting a token. Without
the values below the page only offers the token. To enable it, a GitHub organisation owner of the team registers the
App once (Settings, Developer settings, GitHub Apps, New GitHub App):

- **Homepage URL**: `ALINHA_PUBLIC_URL`. **Callback URL**: `<ALINHA_PUBLIC_URL>/resume`.
- **Request user authorization (OAuth) during installation**: on (the app checks with it that the person who returns
  can see the installation). With it on, GitHub greys out the **Setup URL** and sends the person back to the
  Callback URL instead, with `installation_id`, `setup_action`, `state` and `code`: leave the Setup URL empty.
  **Expire user authorization tokens**: on. **Webhook**: off.
- **Repository permissions**, all **Read-only**: Administration, Metadata, Dependabot alerts, Secret scanning alerts.
  Nothing else, and no account permissions. **Where can this App be installed**: Any account.

Then set the variables `ALINHA_GITHUB_APP_SLUG` (from the App's URL), `ALINHA_GITHUB_APP_CLIENT_ID` and
`ALINHA_GITHUB_APP_ID`, and the secrets `ALINHA_GITHUB_APP_CLIENT_SECRET` (generate one on the App page) and
`ALINHA_GITHUB_APP_PRIVATE_KEY` (generate a private key and paste the whole `.pem`). GitHub refuses secret and
variable names that start with `GITHUB_`, hence the prefix; inside the containers they are still `GITHUB_APP_*`. `openbao-seed` writes the client secret to `secret/alinha/app` (read by the app) and
the App id and key to `secret/providers/code-repository` (read only by the job consumer, which asks GitHub for
read-only installation tokens). After changing `alinha-seed.hcl` or `alinha-worker.hcl`, run `bootstrap.sh` once as
described under OpenBao.

A deploy without `ALINHA_GITHUB_APP_ID` leaves the stored App key as it is (a missing variable must not break the
existing App connections). To remove the key with all its versions (for example after a leak), deploy once with the
variable `ALINHA_GITHUB_APP_REMOVE=true` and without `ALINHA_GITHUB_APP_ID`, then delete `ALINHA_GITHUB_APP_REMOVE`.
App connections then fail with `provider_not_configured` until a new key is set.

## Things to know

- **Realm:** `deploy/Dockerfile.keycloak` builds the production realm from `deploy/keycloak/alinha-realm.json` with
  `scripts/gen-prod-realm.mjs`. `--import-realm` only imports a realm that does not exist yet: after the first
  deploy, realm changes must be made in the admin console (or the `keycloak` database reset). A realm imported
  before back-channel logout (#218) needs it set by hand on the `bff` client: *Backchannel logout URL*
  `http://bff:8081/logout/connect/back-channel/keycloak`, *Backchannel logout session required* on, *Front channel
  logout* off. Without it a removed member's session lasts until the BFF next refreshes their token.
- **OpenBao** is a real server with its data on the `openbao-data` volume (`deploy/openbao/server.hcl`). It is
  healthy only when unsealed. The secrets engine, policies and tokens are set up by hand with the root token
  (`deploy/openbao/bootstrap.sh`). On every deploy the `openbao-seed` job only writes the platform secrets
  (`deploy/openbao/secrets.sh`) with the narrow `BAO_SEED_TOKEN`, and the app waits for it. Staging keeps dev mode
  but seeds with the same narrow token; `deploy/openbao/test-seed.sh` (CI) runs the real server path. See **OpenBao** below.
- **Framework catalogues:** `frameworks/` is mounted read-only into the app, which offers new assessments only the
  versions listed in `frameworks/RELEASES`. The app does not start if that file is missing or one of its lines names
  no catalogue folder.
- **Emails** (Keycloak's verification and password reset, the notifications plugin) go through the SMTP relay in
  `SMTP_*`. Staging sends them to Mailpit instead (http://localhost:8026). Registration and password reset are
  open to anyone, so `web` rate limits `/kc/realms/alinha/login-actions/` per client address (10 a minute, burst
  10, then 429): one address cannot make the relay send mail in bulk. Check the relay's own quota as well.
- **Keycloak admin:** the console is not routed by `web`, and it does not work through an SSH tunnel either: it
  loads its resources from `KC_HOSTNAME` (the public URL, where `/kc/admin` answers 404), so it stops at "Something
  went wrong". Use `kcadm.sh` inside the container instead, logged in with the bootstrap admin the container already
  has in its environment (nothing to type or copy):
  ```sh
  ssh -t ubuntu@<vm> 'docker exec -it alinha-prod-keycloak-1 bash'
  K=/opt/keycloak/bin/kcadm.sh; C="--config /tmp/kcadm.config"
  $K config credentials $C --server http://localhost:8080/kc --realm master \
    --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD"
  # ... the commands below ...
  rm -f /tmp/kcadm.config   # the session holds an admin token
  ```
  `--fields` keeps top-level fields only: to read `attributes`, `get` the user without it.
- **`pnpm-lock.yaml` follows the plugin pointers.** The root lockfile has an importer for every
  `plugins/*/frontend`, and CI and the `web`/`keycloak` images install with `--frozen-lockfile`. A pointer update
  that changes a plugin's `package.json` must commit a regenerated `pnpm-lock.yaml` with it (see `CLAUDE.md`), or
  the release cannot build.
- **Redis** runs with AOF and `appendfsync always` (prod and staging, as in dev) on the `redis` volume. Once a job
  is published it exists only in Redis, so without AOF a restart loses it (`docs/jobs.md`). Do not drop the
  `command:` line. A Redis started with it over a volume that only has `dump.rdb` comes up **empty**, so `deploy.yml`
  first runs `deploy/redis/enable-aof.sh alinha-prod`, which enables AOF on the running server. Run the same script
  (with that stack's compose project name) before recreating any other stack that still runs without AOF.
- **Rolling back past the AOF switch:** a release without the `command:` line starts Redis from `dump.rdb` only. The
  recreate keeps the data as long as the running Redis stops cleanly, because it writes `dump.rdb` on shutdown (the
  image's default save points). A Redis that crashed or was killed leaves `dump.rdb` stale, and the jobs published
  since its last snapshot would be lost: before rolling back, start it with the current release and let it be stopped
  by the rollback. Rolling forward again is covered by the script above.
- **Memory:** limits add up to about 3.2 GB (`mem_limit` in the compose file); the VM has about 4.8 GB free.

## Realm changes made by hand

`--import-realm` never updates an existing realm (see **Realm** above). When a release changes
`deploy/keycloak/alinha-realm.json`, make the same change in the admin console on staging (unless its volumes are
recreated) and on production **before** deploying that release. Recreating the realm there would delete its users.

- **`consultants` group (organization#5, automatic consultant assignment).** The app takes the pool of consultants
  from this group. In the background, after start-up and then every 5 minutes, it creates the group (top level) when
  the realm lacks it and grants it the realm role `consultant` when it lacks that. A failed check is logged as an
  error, `Could not check the 'consultants' group`; assigning a consultant never changes the realm. While the group is
  missing and cannot be created, the app's `/actuator/health` answers `DOWN` (503); an unreachable identity provider
  does not. The container healthcheck reads `/actuator/health/runtime`, which leaves this check out, so the app is not
  restarted for it: whoever monitors the realm reads `/actuator/health`.
  What stays manual, and until it is done new organizations get no consultant (the log warns that the group has no
  enabled members): each consultant must be **in** the group. An account with the role but not in the group gets no
  new assignments. With `kcadm.sh` (see **Keycloak admin** above), for a new or an existing consultant:
  ```sh
  ID=$($K get users $C -r alinha -q username=<email> -q exact=true --fields id --format csv --noquotes)
  # a new one: $K create users $C -r alinha -s username=<email> -s email=<email> -s firstName=.. -s lastName=.. \
  #   -s enabled=true -s emailVerified=true, then remove default-roles-alinha (deploy/keycloak/README.md):
  #   $K remove-roles $C -r alinha --uid $ID --rolename default-roles-alinha
  GID=$($K get groups $C -r alinha -q search=consultants -q exact=true --fields id --format csv --noquotes)
  $K update users/$ID/groups/${GID:?no consultants group} $C -r alinha -s realm=alinha -s userId=$ID -s groupId=$GID -n
  $K remove-roles $C -r alinha --uid $ID --rolename consultant   # the direct role, if any: it comes from the group
  # a new one only (it replaces the password of an existing one):
  #   $K set-password $C -r alinha --userid $ID --new-password '<temporary>' --temporary
  ```
  The group only brings organizations registered from then on. To give a consultant organizations that already
  exist, set their `tenants` (organization ids, `core.tenant`; the automatic assignment counts them as load). This
  replaces the whole list, so read the user first and include the ones they already have:
  ```sh
  $K get users/$ID $C -r alinha   # attributes.tenants: the current list
  $K update users/$ID $C -r alinha -s 'attributes.tenants=["<org-id>","<org-id>"]'
  ```
  It reaches the consultant's token at their next login.
- **Consultant emergency phone (notifications#5, FR34).** Deadline reminders give the client their consultant's
  emergency phone, from the account attribute `emergency_phone`. Realm settings → User profile → Create attribute:
  name `emergency_phone`, display name `Contacto de emergência`, group `user-metadata`, not multivalued, view and
  edit by admin only, validator `pattern` `^\+?( *[0-9]){9,15} *$` (9 to 15 digits, spaces allowed). Then, for each consultant: Users → the user →
  Attributes → `emergency_phone`. A consultant without one is left out of the e-mail; the reminder still goes.

## One-time setup of the VM

1. Runner: repo → Settings → Actions → Runners → New self-hosted runner (Linux, **ARM64**: the VM is aarch64, see
   `publish.yml`). On the VM:
   ```sh
   mkdir ~/actions-runner-alinha && cd ~/actions-runner-alinha
   # download and extract the runner as GitHub shows, then:
   ./config.sh --url https://github.com/PEI-aLinha/alinha --token <TOKEN> --labels prod --name alinha-prod --unattended
   sudo ./svc.sh install ubuntu && sudo ./svc.sh start
   ```
2. GitHub environment `production`: required reviewers, deployment branches = `main`, secrets and variable above.
3. **Lock the runner to `main`'s workflows.** The `if: github.ref == 'refs/heads/main'` and `environment:` lines are
   in the workflow files, so a run dispatched from another branch uses that branch's copy, which could drop them
   and run anything on the VM (the runner has Docker: root-equivalent). Put the runner in its own runner group
   (organisation → Settings → Actions → Runner groups), with access for this repository only and **Selected
   workflows** limited to `PEI-aLinha/alinha/.github/workflows/{deploy,logs,clean}.yml@refs/heads/main`.
4. **Protect the release tags:** repository → Settings → Rules → a tag ruleset for `v*` that blocks updates and
   deletions, so a deployed tag cannot be moved. `deploy.yml` also checks that the tag is on `main`.
5. Reverse proxy: in the `pei-alinha.duckdns.org` block, `proxy_set_header X-Forwarded-For $remote_addr;`
   (back up the file first), then test and reload that Nginx (`nginx -t && nginx -s reload`).
6. Retire the static prototype only when the first deploy runs:
   `docker inspect alinha-web > ~/backups/alinha-web-prototype.json && docker rm -f alinha-web`.
   `/var/www/alinha` stays; recreating that container (same mounts, network `PROXY_NETWORK`, alias
   `alinha-web`) brings the prototype back.

## Trying a release locally (staging)

```sh
make staging-env     # deploy/.env.staging with random secrets
make staging-build   # the production images, built from this checkout
make staging         # http://localhost:8088
make staging-clean   # stop and delete the volumes
```

Staging has the four test personas of `deploy/keycloak/README.md`, with the password `ALINHA_TEST_USER_PASSWORD`
from `deploy/.env.staging`. Production has no test users: its realm only keeps the provisioner's service account.

## Demo (personas and demo organizations)

The demo is staging as its own compose project (`alinha-demo`, its own volumes), with the `demo` profile that seeds
the demo organizations (`backend/app/src/main/resources/db/demo`). It can run next to staging.

```sh
make demo-env        # deploy/.env.demo with random secrets (port 8089, Mailpit 8027)
make demo-build
make demo            # http://localhost:8089, personas as in staging
make demo-reset      # demo organizations back to their seed state (scripts/reset-demo.sh), then restart app
make demo-down
```

**Real AI in the demo (demo data only).** `make demo-env` writes `ALINHA_LLM_PROVIDER=fake`, so every AI answer is the
placeholder "Fake draft.". For Claude through the Anthropic API, edit `deploy/.env.demo` (git-ignored) and run
`make demo` again:

```bash
ALINHA_LLM_PROVIDER=anthropic
ALINHA_LLM_MODEL=claude-sonnet-5-5
ALINHA_ALLOW_NON_EU_LLM=true
ALINHA_LLM_API_KEY=sk-ant-...
```

This processes the context outside the EU and is billed per use: never in an environment that holds real client data.
The same variables work in `deploy/.env.staging`.

`make demo-reset RESET_ARGS=--keycloak` also re-imports the realm. The demo's Keycloak keeps it in the `keycloak`
database, which the script drops and creates again: accounts created during the demo are lost, and every persona
enrols TOTP again.

`deploy/docker-compose.demo.yml` sets `alinha.demo.allow-in-deployment=true`, the only way `DemoProfileGuard` lets
the `demo` profile start on a database that is not on localhost. Never layer it on production.

## OpenBao

Production OpenBao starts **sealed** after every container restart or VM reboot, and stays unhealthy until it is
unsealed. The app waits for it. The **root token is only used by hand**, never by a workflow: setting OpenBao up
(`deploy/openbao/bootstrap.sh`: secrets engine, policies, tokens) needs it, while each deploy's `openbao-seed` only
writes the platform secrets with `BAO_SEED_TOKEN`. Run every command below on the VM.

**Once, before the first deploy that uses it** (the deploy fails waiting for `openbao`, which is expected):

```sh
docker exec alinha-prod-openbao-1 bao operator init -key-shares=3 -key-threshold=2
```

It prints 3 unseal keys and the root token, once. Give one unseal key to each of three team members and keep them
out of the VM and out of the repo. Then unseal and set OpenBao up. `read -s` keeps the tokens out of the shell
history: paste the root token, then the values of the `BAO_APP_TOKEN`, `BAO_SEED_TOKEN`, `BAO_WORKER_TOKEN`, `BAO_BFF_TOKEN` and `BAO_AI_TOKEN` secrets.

```sh
docker exec -it alinha-prod-openbao-1 bao operator unseal   # asks for a key; repeat with a second key
read -rs ROOT; read -rs APP; read -rs SEED; read -rs WORKER; read -rs BFF; read -rs AI
docker exec -e BAO_TOKEN="$ROOT" -e ALINHA_BAO_APP_TOKEN="$APP" -e ALINHA_BAO_SEED_TOKEN="$SEED" \
  -e ALINHA_BAO_WORKER_TOKEN="$WORKER" -e ALINHA_BAO_BFF_TOKEN="$BFF" -e ALINHA_BAO_AI_TOKEN="$AI" alinha-prod-openbao-1 sh /init/bootstrap.sh
docker exec -e BAO_TOKEN="$ROOT" alinha-prod-openbao-1 bao token revoke -self   # the root token is no longer needed
unset ROOT APP SEED WORKER BFF AI
```

Run **Deploy to Production VM** again. `openbao-seed` writes the secrets.

**Changing a policy file** (`deploy/openbao/*.hcl`) or a token: create a root token for the occasion with
`bao operator generate-root` (two key holders), run `bootstrap.sh` as above, then revoke it. Do it **before** the
deploy that ships the change (Release and deploy, step 3).

**After a VM reboot or an OpenBao restart:** run `bao operator unseal` twice (two key holders). Until then the app
cannot read its secrets: `restart: always` keeps restarting it, and it comes up by itself once OpenBao is unsealed.
A deploy before the unseal fails waiting for `openbao`: if a deploy times out, check
`docker exec alinha-prod-openbao-1 bao status` (`Sealed true`) first.

**Token expiry:** `BAO_APP_TOKEN`, `BAO_SEED_TOKEN`, `BAO_WORKER_TOKEN`, `BAO_BFF_TOKEN` and `BAO_AI_TOKEN` are periodic tokens (768h, 32 days), renewed by the OpenBao
healthcheck and by every seed while the stack runs. If the stack is down for more than 32 days they expire: run
`bootstrap.sh` again as above (it recreates them with the same values).

**`secret/alinha/app` belongs to the deploy.** `openbao-seed` writes it with `bao kv put`, which replaces the whole
secret on every deploy, so a key added there by hand is lost on the next one. Add new platform secrets to
`deploy/openbao/secrets.sh` (and the workflow) instead.

**Losing the volume or the unseal keys loses every secret**, including the per-tenant provider credentials
(`TenantSecretStore`): back up the `alinha-prod_openbao-data` volume with the database.

## Rotating a secret

Changing a GitHub secret and deploying is enough only for what is read on every start: the values that
`openbao-seed` writes into OpenBao (`POSTGRES_PASSWORD` and `ALINHA_APP_DB_PASSWORD` as the app sees them,
`KEYCLOAK_PROVISIONER_SECRET`, `SMTP_PASSWORD`), and everything passed to a container's environment. Keycloak's realm
is imported only once and Postgres roles are created only on a fresh volume, so for these **change the running system
first, then the GitHub secret, then deploy**:

| Secret | Change it first in |
|---|---|
| `BFF_CLIENT_SECRET`, `KEYCLOAK_PROVISIONER_SECRET` | Keycloak, client `bff` / `alinha-provisioner` → Credentials (admin console through the SSH tunnel) |
| `SMTP_*` | Keycloak, realm `alinha` → Realm settings → Email (the app reads the new values on deploy) |
| `KEYCLOAK_ADMIN_PASSWORD` | Keycloak, realm `master` → the admin user (the env value is only used on the very first start) |
| `POSTGRES_PASSWORD`, `ALINHA_APP_DB_PASSWORD`, `KEYCLOAK_DB_PASSWORD` | `docker exec -it alinha-prod-postgres-1 psql -U alinha -c '\password <role>'` with role `alinha`, `alinha_app` or `keycloak` |
| `BAO_APP_TOKEN`, `BAO_SEED_TOKEN`, `BAO_WORKER_TOKEN`, `BAO_BFF_TOKEN`, `BAO_AI_TOKEN` | OpenBao: revoke the old token and run `bootstrap.sh` with the new one (see OpenBao) |

`\password` asks for the new value, so it never appears in the shell history or the process list.


## AI Service

`ai-service` (image `ghcr.io/pei-alinha/alinha/ai-service`, built for arm64 by `publish.yml`, scanned by Trivy in CI) drafts
the AI texts of the roadmap for the app's AI Gateway. It is on the internal network only: no published port, not on the
proxy network, so `POST /v1/drafts` cannot be reached from outside and needs the shared `AI_SERVICE_TOKEN` even
inside (`deploy/test-compose.sh` checks the network part).

**Before the first deploy that includes it**, in the `production` environment:

1. Create the secrets `BAO_AI_TOKEN` and `AI_SERVICE_TOKEN` (random), and run `bootstrap.sh` with `ALINHA_BAO_AI_TOKEN`
   as in "OpenBao" (it creates the token and the `alinha-ai-service` policy).
2. Choose the LLM (team decision, #146): set the variables `ALINHA_LLM_PROVIDER` and `ALINHA_LLM_MODEL`, and
   - `openai_compat` (Mistral, Scaleway): `ALINHA_LLM_BASE_URL` and the secret `ALINHA_LLM_API_KEY`;
   - `anthropic_vertex` or `gemini_vertex`: `ALINHA_LLM_GCP_PROJECT`, `ALINHA_LLM_REGION` (an `EU_LLM_REGIONS` region)
     and the secret `ALINHA_GCP_SERVICE_ACCOUNT` (the service account JSON);
   - `anthropic` (Claude through the Anthropic API, **demo data only**: processed outside the EU): the secret
     `ALINHA_LLM_API_KEY` and the variable `ALINHA_ALLOW_NON_EU_LLM=true`. `ALINHA_LLM_MODEL` is e.g.
     `claude-sonnet-5-5`. Switch to `anthropic_vertex` before the environment holds real client data.

   The service refuses to start with a host or region outside the allowlists in `ai-service/src/ai_service/config.py`.

The seed job writes the key and the service token to OpenBao; the service reads them at startup. **Without a working
LLM the platform still runs:** the roadmap and every other page work, and the gateway answers "unavailable" for the AI
draft. A draft is only shown to the client after the consultant validates the roadmap, labelled as AI generated.
