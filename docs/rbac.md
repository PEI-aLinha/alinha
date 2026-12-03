# Access control (NFR07, NFR08)

Every API request needs a valid Keycloak access token and an explicit permission. Only `/actuator/health` is public. Other actuator endpoints are denied. Spring's internal error dispatches (rendering an error response) also skip the token; a direct request to `/error` still needs one.

## Roles

| Realm role | Person |
|---|---|
| `consultant` | Consultant |
| `responsible` | Designated Officer |
| `analyst` | Analyst |
| `registrant` | New account that has not registered its organization yet (ADR 0004). Gets the core `plugins:read` and `session:read` and only what a plugin maps to it, e.g. `organization:register`. Replaced by `responsible` when the organization is registered |

## Token contract

The backend expects these from the Keycloak realm (issue #5):

- Issuer: `KEYCLOAK_ISSUER_URI`, by default `http://localhost:8180/realms/alinha`.
- Audience (`aud`) contains `alinha-api`.
- Roles in `realm_access.roles`.

## Protecting an endpoint

Annotate the controller method, or the class for a default. A method annotation replaces the class annotation.

```kotlin
@RequiresPermission("assessment", "edit")
@PostMapping("/api/assessments")
fun create(...) = ...
```

The application refuses to start if a controller endpoint has no `@RequiresPermission`, or if an annotation names a permission no role is granted (no plugin declares it, or it is declared but missing from every `rolePermissions`), so a forgotten annotation, a typo such as `"assesment"` or a forgotten role mapping fails at startup instead of answering 403 to everyone. Spring's own `BasicErrorController` is the only exemption, and the interceptor lets only Spring's internal error dispatches through: a direct request to `/error` is checked like any endpoint and denied. At request time the interceptor still denies any endpoint without a permission, as a backstop. The startup check only sees annotated controllers (`@RequestMapping` and friends); functional routes are not checked at startup and are always denied at request time, so plugins must use annotated controllers.

An endpoint open to every signed-in role (such as a plugin's `ping`) uses `@RequiresPermission("plugins")`, the core's `plugins:read`.

The core grants every known role `plugins:read` (plugin discovery) and `session:read` (the BFF's `/internal/me`), and every
role of an organization (consultant, Designated Officer, analyst) `user:read` (people's names, `POST /api/users/names`).

## Tenant scope

Realm roles are realm-wide: a `responsible` or `analyst` token has the same permissions in every organisation. `@RequiresPermission` decides *what* a user may do, not *for which organisation*, so on its own it does not stop cross-tenant access.

Tenant isolation comes from `TenantContext` (ADR 0002, #8), which must check the token's `tenants` claim, and from filtering every query by the current tenant. This RBAC layer does not provide either.

## Declaring permissions in a plugin

Declare permissions, their roles and the plugin's menu entries in its `PluginManifest`, and keep `plugin.yaml` in sync (`PluginYamlConsistencyTest` fails the build otherwise). The application refuses to start when:

- two plugins have the same id, or an id is not kebab-case;
- a permission is not in `resource:action` form;
- a role is unknown, or a mapped permission is not in `permissions`;
- two plugins declare the same permission (each permission has exactly one owner, so a plugin cannot grant another plugin's permission);
- a plugin declares a core permission (`plugins:read`, `session:read`, `audit:read`, `user:read`: every permission the core grants is reserved);
- a declared permission is granted to no role (add it to `rolePermissions`): its endpoints would answer 403 to everyone;
- a menu path is not relative kebab-case (`risks/assets`, never `/assets` or `..`);
- a menu entry (`nav`) needs a permission no plugin declares and the core does not own. An entry may use another plugin's permission (e.g. a dashboard entry behind `assessment:read`), but prefer the plugin's own;
- a menu entry's permission is held by no role that opens its area (e.g. a consultant entry behind a permission only responsibles have), so nobody would see it;
- a menu entry is in the onboarding area, which has no menu, or has an `action` without a `resource`;
- two menu entries share the same area and path;
- a controller endpoint has no `@RequiresPermission`, or names a permission no role is granted (undeclared, or declared but missing from `rolePermissions`).

```kotlin
PluginManifest(
    id = "assessment",
    name = "Assessment",
    kind = PluginKind.FEATURE,
    version = "0.1.0",
    permissions = setOf("assessment:read", "assessment:edit"),
    rolePermissions = mapOf(
        "consultant" to setOf("assessment:read"),
        "responsible" to setOf("assessment:read", "assessment:edit"),
        "analyst" to setOf("assessment:read", "assessment:edit"),
    ),
    nav = listOf(NavEntry("Avaliação", "assessment", NavArea.CLIENT, resource = "assessment")),
)
```

`GET /api/plugins` returns every manifest with `nav` limited to the entries the caller may see: in an area its roles open (`consultant` → consultant, `responsible`/`analyst` → client, `registrant` → onboarding, as the shell routes them; the onboarding has no menu) and behind a permission it holds. Role mappings stay on the server.

Analysts follow least privilege: never grant them global results or roadmap permissions. An analyst sees only the
tasks assigned to them (PRODUCT.md, #223): no organization profile or scope (only its name, `organization-summary:read`,
for the session), no external surface, and in an assessment only the questions delegated to them as tasks
(`assessment:answer-assigned`, checked against an open `assessment-question` task assigned to the caller's `sub`).

## Permission catalogue

The permissions the endpoints below use, and the roles granted each one. The source of truth is the code
(`CorePermissions` for the core, each plugin's `PluginManifest`, checked against its `plugin.yaml`): update this table
when a grant changes there.

| Permission | Owner | Consultant | Designated Officer | Analyst | Registrant |
|---|---|---|---|---|---|
| `plugins:read` | core | yes | yes | yes | yes |
| `session:read` | core | yes | yes | yes | yes |
| `audit:read` | core | yes | yes | no | no |
| `assistant:ask` | core | yes | yes | yes | no |
| `user:read` | core | yes | yes | yes | no |
| `organization:register` | organization | no | no | no | yes |
| `organization:read` | organization | yes | yes | no | no |
| `organization-summary:read` | organization | yes | yes | yes | no |
| `organization:edit` | organization | yes | yes | no | no |
| `task:read` | organization | no | yes | yes | no |
| `member:read` | organization | no | yes | no | no |
| `member:manage` | organization | no | yes | no | no |
| `invitation:accept` | organization | no | no | no | yes |
| `assessment:read` | assessment | yes | yes | no | no |
| `assessment:start` | assessment | no | yes | no | no |
| `assessment:answer` | assessment | no | yes | no | no |
| `assessment:answer-assigned` | assessment | no | no | yes | no |
| `assessment:submit` | assessment | no | yes | no | no |
| `assessment:review` | assessment | yes | no | no | no |
| `external-surface:read` | external-surface | yes | yes | no | no |
| `external-surface:manage` | external-surface | yes | yes | no | no |
| `external-surface:activate` | external-surface | no | yes | no | no |

`user:read` names only people related to the current organization (its members, its consultants and whoever is
recorded in its data); anyone else is answered as "Utilizador removido" (#204).

`task:read` gives access to the caller's own tasks only (organization#7). A consultant does not have it, so
`GET /api/organization/tasks/mine` answers 403 even with `X-Alinha-Tenant` set to one of their organizations.

## Endpoint x role matrix

Add a row with each new endpoint.

| Endpoint | Permission | Consultant | Designated Officer | Analyst | Registrant |
|---|---|---|---|---|---|
| `GET /actuator/health` | public | yes | yes | yes | yes |
| `GET /api/plugins` | `plugins:read` | yes | yes | yes | yes |
| `GET /api/<plugin-id>/ping` | `plugins:read` | yes | yes | yes | yes |
| `GET /api/audit/events` | `audit:read` | yes | yes | no | no |
| `POST /api/ai/assistant/ask` | `assistant:ask` | yes | yes | yes | no |
| `POST /api/users/names` | `user:read` | yes | yes | yes | no |
| `GET /api/me` | authenticated (BFF) | yes | yes | yes | yes |
| `GET /internal/me` | `session:read` (BFF only) | yes | yes | yes | yes |
| `POST /auth/refresh` | authenticated (BFF) | yes | yes | yes | yes |
| `POST /auth/logout` | authenticated (BFF) | yes | yes | yes | yes |
| `POST /api/organization/registration` | `organization:register` | no | no | no | yes |
| `GET /api/organization/profile` | `organization:read` | yes | yes | no | no |
| `GET /api/organization/summary` | `organization-summary:read` | yes | yes | yes | no |
| `PUT /api/organization/profile` | `organization:edit` | yes | yes | no | no |
| `GET /api/organization/tasks/mine` | `task:read` (own tasks only) | no | yes | yes | no |
| `GET /api/risk-assets/services` | `critical-service:read` | yes | yes | yes | no |
| `POST /api/risk-assets/services` | `critical-service:create` | no | yes | no | no |
| `GET /api/risk-assets/services/{serviceId}` | `critical-service:read` | yes | yes | yes | no |
| `PUT /api/risk-assets/services/{serviceId}` | `critical-service:edit` | no | yes | no | no |
| `DELETE /api/risk-assets/services/{serviceId}` | `critical-service:delete` | no | yes | no | no |
| `GET /api/risk-assets/assets` | `asset:read` | yes | yes | yes | no |
| `POST /api/risk-assets/assets` | `asset:create` | no | yes | yes | no |
| `GET /api/risk-assets/assets/{assetId}` | `asset:read` | yes | yes | yes | no |
| `PUT /api/risk-assets/assets/{assetId}` | `asset:edit` | no | yes | yes | no |
| `DELETE /api/risk-assets/assets/{assetId}` | `asset:delete` | no | yes | no | no |
| `GET /api/organization/members` | `member:read` | no | yes | no | no |
| `DELETE /api/organization/members/{memberId}` | `member:manage` | no | yes | no | no |
| `GET /api/organization/invitations` | `member:read` | no | yes | no | no |
| `POST /api/organization/invitations` | `member:manage` | no | yes | no | no |
| `DELETE /api/organization/invitations/{invitationId}` | `member:manage` | no | yes | no | no |
| `POST /api/organization/invitations/accept` | `invitation:accept` | no | no | no | yes |
| `GET /api/external-surface/monitoring` | `external-surface:read` | yes | yes | no | no |
| `PUT /api/external-surface/monitoring` | `external-surface:activate` | no | yes | no | no |
| `DELETE /api/external-surface/monitoring` | `external-surface:manage` | yes | yes | no | no |
| `PUT /api/external-surface/hosts` | `external-surface:manage` | yes | yes | no | no |
| `POST /api/external-surface/collections` | `external-surface:manage` | yes | yes | no | no |
| `GET /api/external-surface/evidence` | `external-surface:read` | yes | yes | no | no |
| `POST /api/assessment/assessments` | `assessment:start` | no | yes | no | no |
| `GET /api/assessment/assessments` | `assessment:read` | yes | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}` | `assessment:read` | yes | yes | no | no |
| `PUT /api/assessment/assessments/{assessmentId}/answers/{questionId}` | `assessment:answer` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/assigned-questions/{questionId}` | `assessment:answer-assigned` (delegated questions only) | no | no | yes | no |
| `PUT /api/assessment/assessments/{assessmentId}/assigned-questions/{questionId}/answer` | `assessment:answer-assigned` (delegated questions only) | no | no | yes | no |
| `POST /api/assessment/assessments/{assessmentId}/submit` | `assessment:submit` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/results` | `assessment:review` | yes | no | no | no |
| `GET /api/dashboard-reports/traceability/{framework}` | `traceability:read` | yes | no | no | no |
| `GET /api/dashboard-reports/traceability/{framework}/requirements/{requirementId}` | `traceability:read` | yes | no | no | no |
