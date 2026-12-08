# Security checks in CI

RNF06 (no high or critical OWASP Top 10 finding in the MVP), alinha#38. Four checks, each a script that also runs
locally (Docker only). The first three block a PR; ZAP blocks main and the PRs that touch what it checks.

| Check | What it reads | Fails on | Script | Where |
|---|---|---|---|---|
| Secrets (gitleaks) | the git history | any secret | `ci.yml` job `secrets` | every PR |
| Static analysis (Semgrep) | the code of the repo and of every plugin: Kotlin, TS/React, Python; workflows, Nginx and Spring YAML through the OWASP Top 10 set | an `ERROR`, `HIGH`, `CRITICAL` or `WARNING` finding | `scripts/semgrep.sh` | every PR |
| Dependencies (Trivy) | every lockfile: `gradle.lockfile`, `pnpm-lock.yaml`, `uv.lock`, `requirements*.txt` | a HIGH/CRITICAL with a fixed version | `scripts/dependency-scan.sh` | every PR |
| Running stack (ZAP baseline) | the staging stack built from the commit: headers, cookies, information leaks | a High alert | `scripts/zap-baseline.sh` | `zap.yml`: main, weekly, by hand, PRs on `deploy/nginx` |

Trivy reads its vulnerability database, and Semgrep its rule sets, at run time, not a pinned copy: a CVE published today can fail a PR that
changed nothing near it. That is on purpose: the fix is the same, on any branch.

The AI Service image also gets Trivy's image scan (`ci.yml` job `ai-service`, `ai-service/.trivyignore.yaml`).

## When a check fails

Fix it. If it cannot be fixed, say why where the next person will look, never by turning the check down:

- **Semgrep false positive**: `nosemgrep: <full rule id>` at the end of the flagged line, and the reason in a comment
  on that line or the one above. Never a bare `nosemgrep`, which hides every rule on that line. MEDIUM, LOW and INFO
  findings do not block, but once reviewed they get the same marker, so the report shows only what nobody has looked
  at yet.
- **Vulnerable dependency**: upgrade it. When a BOM holds it back, add a platform above the BOM's version in
  `gradle/libs.versions.toml`, as for Jackson, and drop it when the BOM catches up. A vulnerability with no fix,
  or one that does not reach our code, goes in `.trivyignore.yaml` at the root with the reason and an
  `expired_at` date to look again. There is none yet: create it with the first exception (same format as
  `ai-service/.trivyignore.yaml`); `scripts/dependency-scan.sh` reads it when it exists.
- **ZAP rule that does not apply**: `IGNORE` in `deploy/zap/rules.tsv` (`<id>\tIGNORE\t(<reason>)`).

## Findings and what was done (December 2026)

High and critical first.

| Finding | Severity | What was done |
|---|---|---|
| `jackson-core` / `jackson-databind` 3.2.1 (Spring Boot 4.1.3's BOM): CVE-2026-89407, CVE-2026-89425, CVE-2026-68497, CVE-2026-91776, CVE-2026-91777 | HIGH | **Fixed**: `jackson-bom` 3.2.4 over the Boot BOM in every module and plugin (`build.gradle.kts`) |
| Semgrep `detected-google-gcm-service-account` in `ai-service/.trivyignore.yaml` | ERROR | False positive: a comment quoting the API docs' service-account type field, no key |
| Semgrep `python-logger-credential-disclosure` in `ai_service/errors.py` | WARNING | False positive: logs the path of a request refused for its token, never the token |
| Semgrep `react-dangerouslysetinnerhtml` in the Keycloak theme's `Info.tsx` | WARNING | Keycloak's message HTML goes through keycloakify's `kcSanitize` first |
| Semgrep `spring-actuator-fully-enabled-yaml` in `application.yml` | WARNING | False positive: `include: "*"` lists health indicators of a group; only `health` is exposed on the web |
| Semgrep `request-host-used` in `deploy/nginx/proxy-headers.conf` | WARNING | Accepted: Keycloak builds its links from `KC_HOSTNAME` and checks `redirect_uri`, so a forged `Host` gets nowhere |
| Semgrep `github-actions-mutable-action-tag` (every `actions/*@v4`) | WARNING | Excluded in `scripts/semgrep.sh`: first-party actions on a major tag; third-party ones are pinned by commit already |
| Semgrep supply-chain hints on `pnpm-workspace.yaml` and `dependabot.yml` (release age, trust policy, cooldown) | MEDIUM | Not blocking; follow-up |
| ZAP 10055 CSP `style-src 'unsafe-inline'` on the shell | Medium | Accepted: React's `style` attributes need it (`deploy/nginx/spa-headers.conf`); scripts stay `'self'` only |
| ZAP 90004 no `Cross-Origin-Embedder/Opener/Resource-Policy` | Low | Not blocking; follow-up (Spectre isolation headers in `security-headers.conf`) |

ZAP baseline on the staging stack: 63 rules passed, no High, the Medium and Lows above, and Info notes only.

The baseline is passive (it reads responses, it sends no attack) and not signed in: it covers the shell, the login
pages and the headers, not the authenticated `/api`, whose rules the backend tests cover (`@RequiresPermission`,
tenant isolation). It seldom raises a High: the gate catches the
worst, but the report's Medium and Low alerts are what to read after each run (the `zap-report` artifact).
