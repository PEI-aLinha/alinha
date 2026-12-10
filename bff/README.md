# BFF — Backend for Frontend

**Spring Cloud Gateway** (technical report, 4.2).

- OIDC + MFA login with Keycloak; session stored in Redis.
- Tokens never reach the browser (HttpOnly cookie); token relay to the aLinha Application.
- Rate limiting backed by Redis.

## Running it (dev)

```bash
docker compose -f deploy/docker-compose.dev.yml up -d   # Redis + Keycloak
BAO_TOKEN=dev-app-token ./gradlew :app:bootRun          # app on :8080
BAO_TOKEN=dev-bff-token SPRING_PROFILES_ACTIVE=dev ./gradlew :bff:bootRun   # BFF on :8081
```

Vite proxies `/api`, `/oauth2` and `/auth` to `:8081`. The Keycloak client is `bff`, callback
`http://localhost:8081/login/oauth2/code/keycloak`. The `dev` profile (`application-dev.yml`) supplies a non-`Secure` cookie for plain
http; without it the BFF sets `Secure` cookies.

**Secrets (NFR09):** the Keycloak client secret is read from OpenBao at startup (Spring Cloud Vault, `secret/alinha/bff`,
key `spring.security.oauth2.client.registration.keycloak.client-secret`), with the BFF's own token (`BAO_TOKEN`, policy
`deploy/openbao/alinha-bff.hcl`: read that path only). It fails fast: without a reachable OpenBao and a valid token the
BFF does not start. The dev seed (`deploy/openbao/init.sh`) writes `dev-bff-secret`, the secret of the dev realm's `bff`
client. Tests run with `spring.cloud.vault.enabled=false` and a test secret.

### Behind Nginx

Run with `SPRING_PROFILES_ACTIVE=prod`: only that profile sets `forward-headers-strategy: framework`
(`application-prod.yml`), so the limiter sees the client address instead of Nginx's. Without it the BFF ignores
`X-Forwarded-*`. Trusting the header is only safe when the BFF is reachable **only** through Nginx: Nginx must
overwrite `X-Forwarded-For` (`proxy_set_header X-Forwarded-For $remote_addr`;
`$proxy_add_x_forwarded_for` appends and is not enough) and the BFF port must not be published.
If `:8081` is reachable directly, anyone can spoof the header and dodge the IP-keyed limiter.

| Variable | Default | Purpose |
|---|---|---|
| `ALINHA_APP_URL` | `http://localhost:8080` | the application behind the gateway |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | session store and rate limiter |
| `BFF_CLIENT_ID` | `bff` | Keycloak client id (the secret is in OpenBao) |
| `BAO_ADDR` / `BAO_TOKEN` | `http://localhost:8200` / none | OpenBao and the BFF's token (required) |
| `BFF_REDIRECT_URI` | `http://localhost:8081/login/oauth2/code/keycloak` | OIDC callback |
| `BFF_AFTER_LOGIN_URI` / `BFF_POST_LOGOUT_URI` | `http://localhost:5173/` | where the browser returns |
| `KEYCLOAK_ISSUER_URI` | `http://localhost:8180/realms/alinha` | issuer the tokens carry (public URL); back-channel logout tokens must name it |
| `BFF_COOKIE_SECURE` | `true` (`false` in `dev`) | `false` only for local http |
| `BFF_RATE_LIMIT_ENABLED` / `BFF_RATE_LIMIT_REQUESTS` / `BFF_RATE_LIMIT_WINDOW` | `true` / `120` / `1m` | fixed-window limit per user, and per address on the login |
| `BFF_RATE_LIMIT_IP_API_REQUESTS` | `1200` | per-address limit on `/api/**` + `/auth/**` (one office NAT shares it) |
| `BFF_RATE_LIMIT_AI_USER_REQUESTS` / `BFF_RATE_LIMIT_AI_TENANT_REQUESTS` | `10` / `30` | the AI assistant route: per user, and per tenant (an organization shares the second) |

## Sessions and tokens

- Cookie `ALINHA_SESSION` (`HttpOnly`, `SameSite=Lax`, 8 h) holds only the session id; the tokens live in Redis.
- The CSRF token is bound to the session (`SessionCsrfTokenRepository`, #222): it is kept in the Redis session and
  checked only against it. The BFF also writes it to a readable `XSRF-TOKEN` cookie, which the shell echoes in
  `X-XSRF-TOKEN` on writes (`withCsrf` in `frontend/shell/src/http.ts`). A token from another session, or a
  cookie/header pair the BFF never issued, gets 403 `CSRF_INVALID`. The token is created on the first signed-in
  request (`/api/me`); anonymous calls such as health probes start no session. If the cookie goes missing, the next
  request writes it again.
- `POST /auth/logout` (CSRF-protected) clears the session and ends the Keycloak SSO session (RP-initiated logout).
  The redirect names the client with `client_id` and never carries the ID token (`id_token_hint`), so no token ends
  up in the address bar, the history or proxy logs; Keycloak asks the person to confirm the logout instead.
  The answer is a redirect to Keycloak, so the shell must submit a **full-page form POST** (with the
  `X-XSRF-TOKEN` value as a hidden `_csrf` field), not `fetch`: fetch would follow the redirect to Keycloak and fail
  CORS instead of navigating the browser.
- `POST /auth/refresh` forces a new access token from the stored refresh token (used after registration, #102, and
  by the shell when the app refuses an organization, #218).
- When Keycloak refuses the refresh token (`invalid_grant`: the SSO session ended, the account was removed or
  disabled), on `/auth/refresh`, `/api/me` or a relayed `/api` call, the BFF session is deleted and the call answers
  401. Other token endpoint errors (Keycloak unreachable) keep the session.
- **Back-channel logout** (#218): when a Keycloak session ends (a member removed, which calls Keycloak's user
  logout; an admin logout; a session revoked in the console), Keycloak posts a signed logout token to
  `/logout/connect/back-channel/keycloak` and the BFF deletes the matching sessions from Redis at once, so the
  person's next call answers 401. Spring Security checks the token (signature from the JWK set, `iss` =
  `KEYCLOAK_ISSUER_URI`, `aud` = the client, the logout event). The `sid` → session links live in Redis
  (`alinha:bff:oidc:*`, `RedisOidcSessionRegistry`) so any instance can answer. The endpoint needs no session or
  CSRF token and is only for Keycloak: Nginx does not route `/logout/**`, so it is reachable only inside the network.
  The `bff` client's *Backchannel logout URL* points at it (`deploy/keycloak/README.md`).
- Rate limiting, all before authentication except the per-user limit; it fails open when Redis is unavailable:
  - `/oauth2/**` + `/login/**`: per address (`BFF_RATE_LIMIT_REQUESTS`).
  - `/api/**` + `/auth/**`: per address in a separate, higher bucket (`BFF_RATE_LIMIT_IP_API_REQUESTS`, since a
    whole office NAT shares it and a forged session cookie must still be counted), and per user (token `sub`,
    `BFF_RATE_LIMIT_REQUESTS`) once authenticated.
  - `POST /api/ai/assistant/ask` and `POST /api/assistant/conversations/{id}/messages`: their own, tighter buckets
    *instead of* the per-user one — per user and per tenant
    (`BFF_RATE_LIMIT_AI_USER_REQUESTS`, `BFF_RATE_LIMIT_AI_TENANT_REQUESTS`), because each call is a paid LLM
    request. The tenant is the `X-Alinha-Tenant` header when the token lists it (case and padding do not make
    another organization), otherwise the token's only one.

## What the frontend shell expects (issue #14)

- `GET /api/me` → `200` with `MeDto` (`frontend/packages/api-client/src/index.ts`): user, roles,
  `<resource>:<action>` permissions and organizations (`id` = tenant UUID, `slug`, `name`).
  `401` when there is no session — **not a 302 to the login** (Spring Security's default for browsers): `/api/**`
  must answer 401 to XHR/fetch, and no `/api/**` route ever answers 3xx. The shell does not follow redirects and treats one as "no session" too, but a 401
  is the contract. Organizations come from `/internal/me`, which the app derives from the access token. `/api/me`
  first renews an access token older than 10 s (`alinha.bff.me-token-max-age`), so a reload shows a client assigned
  or removed since the login (#218); after `/auth/refresh` the change is visible without a reload.
- Login at `/oauth2/authorization/keycloak` (`LOGIN_PATH` in `frontend/shell/src/session/login.ts`); with `?signup`
  Keycloak opens its registration page instead (OIDC `prompt=create`), for someone who has no account yet (ADR 0007).
  After the login, send the browser to `/`; the shell returns to the page the person was opening.
- Forward the `X-Alinha-Tenant` header to the app unchanged. The shell sends it on every call made inside an
  organization, and never on the consultant's portfolio. It only *chooses* among the organizations the token already
  allows: the app checks it against the token (`TenantContext`, issue #8) and answers 403 for a consultant's
  unassigned organization or a client user's other organization. Decision: `docs/adr/0002-tenant-selection-header.md`.
- A `401` from any other `/api` call makes the shell re-check `/api/me`; it only goes to the login when `/api/me`
  also answers `401`.
- A `403` for the organization (`TENANT_FORBIDDEN`, or an empty `403`) makes the shell call `POST /auth/refresh` and
  then `/api/me` again, once per burst and at most every 30 s (`frontend/shell/src/session/refresh.ts`, #218). A
  client removed from a consultant leaves the switcher and its pages show "no access"; a refused refresh ends the
  session, so `/api/me` answers `401` and the shell goes to the login.
