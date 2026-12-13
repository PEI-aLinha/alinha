# Keycloak

> **Local development only.** This realm has `sslRequired: none`, a committed dev client secret and
> test passwords. Never import it as is into staging or production: `deploy/Dockerfile.keycloak` turns it into the
> production realm with `scripts/gen-prod-realm.mjs` (secrets, test passwords and URLs from the environment).

The `alinha` realm is imported from `alinha-realm.json` by `start-dev --import-realm`. The import
only runs when the realm does not exist; after editing the file, recreate the container:

```bash
docker compose -f deploy/docker-compose.dev.yml up -d --force-recreate keycloak
```

- Admin console: http://localhost:8180 (admin / admin, or `KEYCLOAK_ADMIN*` from `deploy/.env`)
- Realm: `alinha`
- All dev users have the password `alinha-dev-1` and **must set up TOTP on first login** (MFA).
- Login, TOTP setup and emails default to European Portuguese (`pt`).
- The login pages use the aLinha theme (`loginTheme: alinha`) from [`frontend/keycloak-theme`](../../frontend/keycloak-theme).
  Build it before starting Keycloak (`pnpm --filter @alinha/keycloak-theme build-keycloak-theme`); without the jar,
  Keycloak shows its own theme.

## Realm settings that matter

- **Required actions are listed in full.** An import registers only the required actions in `requiredActions`, so
  one missing from the list does not exist in the realm. `VERIFY_EMAIL` (priority 10) runs before `CONFIGURE_TOTP`
  (20, default action): a self-registered account confirms its email first, then sets up TOTP.
  `TERMS_AND_CONDITIONS` is listed but off until the terms page exists (#128).
- **Password policy:** at least 12 characters with letters and numbers, at most 128, not the email or username
  (the prototype's rules). The registration page shows them from the policy. An import fails if a seed password
  breaks the policy, which is why the dev password is `alinha-dev-1`.
- **Brute-force detection:** after 10 failures the account waits 1 minute, growing up to 15 minutes; failures are
  forgotten after 12 hours.

`start-dev` keeps its database in H2 inside the container. Recreating the Keycloak container
re-imports the realm and wipes every enrolled TOTP, so each user must scan the QR code again.

## Test users

| Person | Username | Realm role | Tenant claim |
|---|---|---|---|
| Rui Santos | `rui.santos@compagueda.pt` | `responsible` | `tenant_id` = Componentes Águeda |
| Pedro Almeida | `pedro.almeida@tiagueda.pt` | `analyst` | `tenant_id` = Componentes Águeda |
| Marta Ferreira | `marta.ferreira@alinha.pt` | `consultant` (group `consultants`) | `tenants` = all twelve demo organisations (below) |
| João Pereira | `joao.pereira@alinha.pt` | `consultant` (group `consultants`) | `tenants` = Metalúrgica de Aveiro |

Pedro's `@tiagueda.pt` address is intentional: he is the external IT analyst working for
Componentes Águeda, per the prototype personas.

Dev tenant UUIDs, reused by the persona seed data (#42):

| Organisation | UUID | Seed data |
|---|---|---|
| Componentes Águeda (Rui's factory) | `11111111-1111-4111-8111-111111111111` | profile, applicability answers, CNCS qualification (important); a validated NIS2 assessment with its plan under way (some actions done, some overdue); code repository and external surface evidence with failures; assets, critical services, risks, tasks and notifications; a second NIS2 assessment ready to submit |
| Metalúrgica de Aveiro | `22222222-2222-4222-8222-222222222222` | profile, applicability answers, CNCS qualification; NIS2 assessment waiting for the consultant's validation; external surface evidence, assets, risks and notifications |
| Ten more clients (Cerâmica do Vouga … Moldes Marinha) | `33333333-…` to `99999999-…`, `aaaaaaaa-…` to `cccccccc-…` (same pattern) | profile |

The seed data is in `backend/app/src/main/resources/db/demo/` (Flyway repeatable scripts, a `core.tenant` row for
each organisation), loaded only when the app runs with the `demo` Spring profile. Without it the menu shows the
tenant UUID instead of the organization name. `DemoSeedIntegrationTest` checks that Marta's `tenants` and the seed
stay the same list.

Componentes Águeda has two NIS2 assessments. The newest is a draft with every basic and substantial question
answered, which «Avaliação» shows: Rui can press "Submeter avaliação" in the demo and the engine computes the results
and the roadmap. Until then «Resultados», «Roadmap» and the dashboard show the validated one. Submitting the draft
starts a new plan, which the consultant has to validate, and cancels the open tasks of the old one.

`R__demo_assessment_story.sql` holds what the product derives from the answers and the provider evidence (results,
roadmaps, current state, tasks, notifications, dashboard read models). It is generated, never edited by hand: after
changing the demo answers or evidence, run
`DEMO_SEED_WRITE=true ./gradlew :app:test --tests '*DemoStoryGeneratorTest*'`.

The persona accounts have fixed user ids in the realm, which the seed uses as assignees and recipients. A realm
imported before that has other ids: re-import it with `./scripts/reset-demo.sh --keycloak`.

To put the demo organisations back to the seed state, run `./scripts/reset-demo.sh` and restart the app (add
`--keycloak` to re-import the realm too; on the demo stack: `make demo-reset RESET_ARGS=--keycloak`). Data of
organisations registered during the demo is not touched, but `--keycloak` removes their Keycloak accounts.

Marta can act on all twelve organisations; João only on Metalúrgica de Aveiro, so "organization not
assigned to this consultant" (403) can be exercised locally.

## Consultants

A consultant is a member of the `consultants` group, which grants the `consultant` realm role. To add one, create
the account, remove `default-roles-alinha` from it (see below) and add it to the group; do not map the role directly.
The group is also the pool for automatic assignment (organization#5): when an organization registers, the app
reads the group's members through `alinha-provisioner` and adds the organization to one consultant's `tenants`. A
group and not the role, because listing a role's users needs `view-realm`, which the provisioner does not have.
Remove a consultant from the group, or disable the account, to stop new assignments; the organizations already in
their `tenants` stay until an admin removes them.
An existing dev realm with no `consultants` group gets it from the app, in the background (`deploy/DEPLOYMENT.md`), but
empty: recreate the realm (command at the top) to get the demo consultants. With no consultant to take it, a new
organization stays without one. When the assignment itself fails, the listener tries four times; after the last failure
it logs an error and the event publication stays incomplete, which nothing retries yet (see docs/events.md).

## Self-registration and the provisioner (ADR 0004)

- The login page has **Registar** (email as username, verified email through Mailpit, TOTP on first login).
- A new account gets the default role `default-roles-alinha`, which includes `registrant` and no `tenant_id`.
  The seed users above keep only their explicit role, because an import does not add the default role.
- **Every** account created later through the admin console or the Admin API also gets the default role, and so
  `registrant`. When creating a consultant or analyst by hand, remove `default-roles-alinha` from it. Code that creates
  accounts (`IdentityDirectory`) must do the same.
- **No account console.** The default role has no `account` client roles (`view-profile`, `manage-account`), and the
  seed users never had them, so nobody can open the account console. This is deliberate: the platform's own pages
  hold the user's data, a forgotten password goes through *Esqueceu-se da palavra-passe?* on the login page, and a
  lost TOTP device is reset by an admin (*Credentials* → delete OTP; the user enrols again on the next login).
- `alinha-provisioner` is a confidential client with a service account (`realm-management`: `manage-users`,
  `view-users`). When an organization is registered, the app sets `tenant_id`, maps `responsible`, maps the other
  roles of `default-roles-alinha` (`offline_access`, `uma_authorization`) directly and then removes the composite, so
  only `registrant` goes away. It cannot create roles or read clients, but `manage-users`
  can map **any** realm role (`consultant` included) to any user, and add any user to `consultants`: treat its secret
  like an admin credential.
- `tenant_id` and `tenants` are admin-only in the user profile (view and edit `admin`), and unmanaged attributes are
  off, so a user cannot set them in the registration form (or an account console, if one is ever enabled). Keep it that way: a user who could
  write `tenant_id` could enter another organization.
- Its dev secret (`dev-provisioner-secret`) is also seeded in OpenBao as `identity.provisioner-secret`; the app reads
  it from there, never from config files. Outside local development use a new secret and never this one.
- The default role only exists in a realm created from this file. An existing dev realm must be recreated
  (command above), or self-registered accounts get no `registrant` role and are refused (403).

## Token contract

The `bff` client adds these to the access token. Backend contract: [`docs/tenancy.md`](../../docs/tenancy.md)
and [`docs/rbac.md`](../../docs/rbac.md).

- `aud` includes `alinha-api`
- `sub` is the Keycloak user id (`basic` client scope). Without it the backend refuses registration (403), so an
  existing realm imported before this scope was listed needs it added to `bff` by hand
- `realm_access.roles` contains the realm role (`roles` client scope)
- `tenant_id` — user attribute, string UUID, for `responsible` and `analyst`
- `tenants` — multivalued user attribute, list of UUID strings, for `consultant`

The BFF forwards `X-Alinha-Tenant` unchanged for consultants. The secret in the export is dev-only.

## Logout

- **Back-channel logout** (#218): when a Keycloak session ends (a member removed, which calls the user logout; an
  admin logout; an account disabled), Keycloak posts a logout token to the `bff` client's *Backchannel logout URL*,
  and the BFF deletes that session at once (`bff/README.md`). Dev: `http://host.docker.internal:8081/...` (the BFF
  runs on the host; `docker-compose.dev.yml` maps the name on Linux). Production: `http://bff:8081/...`, inside the
  network (`scripts/gen-prod-realm.mjs`). *Backchannel logout session required* is on, so the token names the
  session (`sid`). A realm imported before this needs both set on the `bff` client by hand (Client → Settings →
  Logout settings), or recreated (command above).
- **Keep *Revoke Refresh Token* off** (Realm settings → Tokens; `revokeRefreshToken: false` in the export). The BFF
  does not serialize the refreshes of one session, so with rotation on, two requests at once (two tabs) would use the
  same refresh token, the second would get `invalid_grant`, and the person would be logged out.
- **RP-initiated logout** (`POST /auth/logout`) sends the browser to Keycloak with `client_id`, not the ID token, so
  Keycloak asks the person to confirm the logout before it returns to the shell.

## Email

Keycloak sends mail through Mailpit (`mailpit:1025`). The UI is at http://localhost:8025.
