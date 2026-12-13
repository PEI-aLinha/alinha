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

The core grants every known role `plugins:read` (plugin discovery) and `session:read` (the BFF's `/internal/me`), and every
role of an organization (consultant, Designated Officer, analyst) `user:read` (people's names, `POST /api/users/names`).

A permission is not enough without an organization: an endpoint that is not `@TenantAgnostic` needs a tenant. A registrant has none yet, so although it holds `plugins:read` it reaches only the `@TenantAgnostic` endpoints, such as `GET /api/plugins`. The plugins' temporary `ping` endpoints, which used `plugins:read` inside an organization, were removed instead of being opened to registrants (alinha#222).

## Tenant scope

Realm roles are realm-wide: a `responsible` or `analyst` token has the same permissions in every organisation. `@RequiresPermission` decides *what* a user may do, not *for which organisation*, so on its own it does not stop cross-tenant access.

Tenant isolation comes from `TenantContext` (ADR 0002, #8), which must check the token's `tenants` claim, and from filtering every query by the current tenant. This RBAC layer does not provide either.

## Declaring permissions in a plugin

Declare permissions, their roles and the plugin's menu entries in its `PluginManifest`, and keep `plugin.yaml` in sync (`PluginYamlConsistencyTest` fails the build otherwise). The application refuses to start when:

- two plugins have the same id, or an id is not kebab-case;
- a permission is not in `resource:action` form;
- a role is unknown, or a mapped permission is not in `permissions`;
- two plugins declare the same permission (each permission has exactly one owner, so a plugin cannot grant another plugin's permission);
- a plugin declares a core permission (`plugins:read`, `session:read`, `audit:read`, `audit:read-all`, `user:read`: every permission the core grants is reserved);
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

A permission on a menu entry or a page (#209) only hides it: what protects the data is the permission on the endpoint.
The question page names none, since it serves both the Designated Officer and the analyst.

Analysts follow least privilege: never grant them global results or roadmap permissions. An analyst sees only the
tasks assigned to them (PRODUCT.md, #223): no organization profile or scope (only its name, `organization-summary:read`,
for the session), no external surface, and in an assessment only the questions delegated to them as tasks
(`assessment:answer-assigned`, checked against an open `assessment-question` task assigned to the caller's `sub`).

`dashboard:read` hands out personal data of one person: the name, work e-mail and emergency phone (FR34) of the
organization's current consultant (`GET /api/dashboard-reports/summary`, dashboard-reports#4), as the client's contact
for urgent matters. Only the Designated Officer and the consultant hold it; an analyst does not. The e-mail and phone
are read from the core's `ConsultantContacts` on each call and returned, never stored, logged or put in an event, and
a former consultant is never returned (see the contract).

## Permissions and endpoints

Generated from the code by `backend/app/src/test/kotlin/pt/alinha/RbacDocTest.kt`: `@RequiresPermission` and
`@TenantAgnostic` on each controller, and the role grants of `CorePermissions` and every plugin's `PluginManifest`.
(`PluginYamlConsistencyTest` separately checks each manifest's `permissions` against its `plugin.yaml`; role grants
live only in Kotlin.) The test fails when this part drifts from the code; to rewrite it, run

```bash
RBAC_WRITE=true ./gradlew :app:test --tests '*RbacDocTest*'
```

The rewriting run fails on purpose: review the diff and run the test again without the variable. In the catalogue,
"Endpoints" counts the endpoints that require the permission, including those a role holding it cannot reach without
an organization.

`audit:read-all` shows no endpoint in the generated catalogue because `GET /api/audit/events` is annotated
`audit:read`; the controller checks `audit:read-all` itself to allow listing more than one record (`docs/audit.md`).

`user:read` names only people related to the current organization (its members, its consultants and whoever is
recorded in its data); anyone else is answered as "Utilizador removido" (#204).

`task:read` gives access to the caller's own tasks only (organization#7). A consultant does not have it, so
`GET /api/organization/tasks/mine` answers 403 even with `X-Alinha-Tenant` set to one of their organizations.

`audit:read` (consultant and Designated Officer, never the analyst) reads the history of one record of the current
organization. The Designated Officer uses it for the **per-record history** in the client area (the "Histórico" tab of
a risk or an asset); the full "Histórico" page across the organization is **consultant-only** (US09) and needs
`audit:read-all`. Without `audit:read-all`, the plugin that owns the record decides whether the caller may see it,
and a type no plugin declares is refused (`AuditVisibility`, see `docs/audit.md`, #319).

Served by the BFF or public, so not in the generated table:

| Endpoint | Access |
|---|---|
| `GET /actuator/health` | public |
| `GET /api/me` | signed in (BFF) |
| `POST /auth/refresh` | signed in (BFF) |
| `POST /auth/logout` | signed in (BFF) |

<!-- rbac:generated:start -->
### Permission catalogue

`@TenantAgnostic` counts the endpoints that need no organization: the only ones a registrant reaches.

| Permission | Consultant | Designated Officer | Analyst | Registrant | Endpoints | `@TenantAgnostic` |
|---|---|---|---|---|---|---|
| `assessment:answer` | no | yes | no | no | 1 | none |
| `assessment:answer-assigned` | no | no | yes | no | 2 | none |
| `assessment:comment` | yes | yes | no | no | 1 | none |
| `assessment:delegate` | no | yes | no | no | 3 | none |
| `assessment:read` | yes | yes | no | no | 5 | none |
| `assessment:return` | yes | no | no | no | 1 | none |
| `assessment:review` | yes | no | no | no | 5 | none |
| `assessment:start` | no | yes | no | no | 1 | none |
| `assessment:submit` | no | yes | no | no | 1 | none |
| `asset:create` | no | yes | yes | no | 3 | none |
| `asset:delete` | no | yes | no | no | 1 | none |
| `asset:edit` | no | yes | yes | no | 2 | none |
| `asset:read` | yes | yes | yes | no | 4 | none |
| `assistant:ask` | yes | yes | yes | no | 3 | none |
| `audit:read` | yes | yes | no | no | 1 | none |
| `audit:read-all` | yes | no | no | no | none | none |
| `code-repository:assign` | yes | yes | no | no | 2 | none |
| `code-repository:connect` | yes | yes | yes | no | 5 | none |
| `code-repository:read` | yes | yes | yes | no | 3 | none |
| `conversation:read` | yes | yes | yes | no | 2 | none |
| `conversation:review` | yes | no | no | no | 8 | 1 |
| `conversation:write` | yes | yes | yes | no | 13 | none |
| `critical-service:create` | no | yes | no | no | 1 | none |
| `critical-service:delete` | no | yes | no | no | 1 | none |
| `critical-service:edit` | no | yes | no | no | 2 | none |
| `critical-service:read` | yes | yes | yes | no | 2 | none |
| `dashboard:read` | yes | yes | no | no | 4 | none |
| `external-surface:activate` | no | yes | no | no | 1 | none |
| `external-surface:manage` | yes | yes | no | no | 3 | none |
| `external-surface:read` | yes | yes | no | no | 2 | none |
| `invitation:accept` | no | no | no | yes | 2 | 2 |
| `member:manage` | no | yes | no | no | 4 | none |
| `member:read` | no | yes | no | no | 3 | none |
| `notification:edit` | yes | yes | yes | no | 2 | none |
| `notification:read` | yes | yes | yes | no | 4 | 2 |
| `organization-summary:read` | yes | yes | yes | no | 2 | none |
| `organization:edit` | yes | yes | no | no | 5 | none |
| `organization:read` | yes | yes | no | no | 2 | none |
| `organization:register` | no | no | no | yes | 1 | 1 |
| `plugins:read` | yes | yes | yes | yes | 1 | 1 |
| `portfolio:read` | yes | no | no | no | 8 | 8 |
| `risk:edit` | yes | no | no | no | 9 | none |
| `risk:read` | yes | yes | no | no | 5 | none |
| `risk:read-draft` | yes | no | no | no | none | none |
| `roadmap:assign` | yes | no | no | no | 3 | none |
| `roadmap:edit` | yes | no | no | no | 2 | none |
| `roadmap:progress` | no | yes | no | no | 2 | none |
| `roadmap:read` | yes | yes | no | no | 2 | none |
| `session:read` | yes | yes | yes | yes | 1 | 1 |
| `task:manage` | no | yes | no | no | 4 | none |
| `task:read` | no | yes | yes | no | 2 | none |
| `traceability:read` | yes | no | no | no | 2 | none |
| `user:read` | yes | yes | yes | no | 1 | none |

### Endpoint × role

A registrant has no organization yet, so it reaches only `@TenantAgnostic` endpoints. On every other
endpoint a consultant also names one of their assigned organizations in the `X-Alinha-Tenant` header.

| Endpoint | Permission | Consultant | Designated Officer | Analyst | Registrant |
|---|---|---|---|---|---|
| `POST /api/ai/assistant/ask` | `assistant:ask` | yes | yes | yes | no |
| `GET /api/assessment/assessments` | `assessment:read` | yes | yes | no | no |
| `POST /api/assessment/assessments` | `assessment:start` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}` | `assessment:read` | yes | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/ai-suggestions` | `assessment:read` | yes | yes | no | no |
| `POST /api/assessment/assessments/{assessmentId}/ai-suggestions` | `assessment:review` | yes | no | no | no |
| `DELETE /api/assessment/assessments/{assessmentId}/ai-suggestions` | `assessment:review` | yes | no | no | no |
| `PUT /api/assessment/assessments/{assessmentId}/ai-suggestions/items/{itemId}` | `assessment:review` | yes | no | no | no |
| `PUT /api/assessment/assessments/{assessmentId}/answers/{questionId}` | `assessment:answer` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/assigned-questions/{questionId}` | `assessment:answer-assigned` | no | no | yes | no |
| `PUT /api/assessment/assessments/{assessmentId}/assigned-questions/{questionId}/answer` | `assessment:answer-assigned` | no | no | yes | no |
| `GET /api/assessment/assessments/{assessmentId}/comments` | `assessment:read` | yes | yes | no | no |
| `POST /api/assessment/assessments/{assessmentId}/comments` | `assessment:comment` | yes | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/delegations` | `assessment:delegate` | no | yes | no | no |
| `PUT /api/assessment/assessments/{assessmentId}/delegations/{questionId}` | `assessment:delegate` | no | yes | no | no |
| `DELETE /api/assessment/assessments/{assessmentId}/delegations/{questionId}` | `assessment:delegate` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/results` | `assessment:read` | yes | yes | no | no |
| `POST /api/assessment/assessments/{assessmentId}/return` | `assessment:return` | yes | no | no | no |
| `POST /api/assessment/assessments/{assessmentId}/submit` | `assessment:submit` | no | yes | no | no |
| `GET /api/assessment/assessments/{assessmentId}/triage` | `assessment:review` | yes | no | no | no |
| `POST /api/assessment/assessments/{assessmentId}/validate` | `assessment:review` | yes | no | no | no |
| `GET /api/assessment/roadmap` | `roadmap:read` | yes | yes | no | no |
| `POST /api/assessment/roadmap/actions` | `roadmap:edit` | yes | no | no | no |
| `PUT /api/assessment/roadmap/actions/{actionId}/assignment` | `roadmap:assign` | yes | no | no | no |
| `PUT /api/assessment/roadmap/actions/{actionId}/progress` | `roadmap:progress` | no | yes | no | no |
| `POST /api/assessment/roadmap/actions/{actionId}/remind` | `roadmap:assign` | yes | no | no | no |
| `PUT /api/assessment/roadmap/actions/{actionId}/status` | `roadmap:progress` | no | yes | no | no |
| `GET /api/assessment/roadmap/assignees` | `roadmap:assign` | yes | no | no | no |
| `GET /api/assessment/roadmap/triage` | `roadmap:edit` | yes | no | no | no |
| `GET /api/assessment/roadmaps` | `roadmap:read` | yes | yes | no | no |
| `GET /api/assistant/briefing` | `conversation:review` | yes | no | no | no |
| `GET /api/assistant/conversations` | `conversation:read` | yes | yes | yes | no |
| `POST /api/assistant/conversations` | `conversation:write` | yes | yes | yes | no |
| `GET /api/assistant/conversations/active-handoff` | `conversation:review` | yes | no | no | no |
| `PATCH /api/assistant/conversations/{id}` | `conversation:write` | yes | yes | yes | no |
| `DELETE /api/assistant/conversations/{id}` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/actions/{actionId}/continue` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/actions/{actionId}/continue/stream` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/actions/{actionId}/result` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/handback` | `conversation:review` | yes | no | no | no |
| `POST /api/assistant/conversations/{id}/handoff` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/messages` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/messages/stream` | `conversation:write` | yes | yes | yes | no |
| `PUT /api/assistant/conversations/{id}/messages/{messageId}/feedback` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/policy-draft` | `conversation:write` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/reply` | `conversation:review` | yes | no | no | no |
| `POST /api/assistant/conversations/{id}/review` | `conversation:review` | yes | no | no | no |
| `POST /api/assistant/conversations/{id}/suggest-reply` | `conversation:review` | yes | no | no | no |
| `GET /api/assistant/conversations/{id}/typing` | `conversation:read` | yes | yes | yes | no |
| `POST /api/assistant/conversations/{id}/typing` | `conversation:write` | yes | yes | yes | no |
| `DELETE /api/assistant/conversations/{id}/typing` | `conversation:write` | yes | yes | yes | no |
| `GET /api/assistant/feedback/summary` | `conversation:review` | yes | no | no | no |
| `GET /api/assistant/handoffs` | `conversation:review` | yes | no | no | no |
| `GET /api/assistant/policies` | `assistant:ask` | yes | yes | yes | no |
| `GET /api/assistant/portfolio/conversations` | `portfolio:read` | yes | no | no | no |
| `POST /api/assistant/portfolio/conversations` | `portfolio:read` | yes | no | no | no |
| `GET /api/assistant/portfolio/conversations/{id}` | `portfolio:read` | yes | no | no | no |
| `DELETE /api/assistant/portfolio/conversations/{id}` | `portfolio:read` | yes | no | no | no |
| `POST /api/assistant/portfolio/conversations/{id}/actions/{actionId}/result` | `portfolio:read` | yes | no | no | no |
| `POST /api/assistant/portfolio/conversations/{id}/messages` | `portfolio:read` | yes | no | no | no |
| `POST /api/assistant/portfolio/conversations/{id}/messages/stream` | `portfolio:read` | yes | no | no | no |
| `GET /api/assistant/sources` | `assistant:ask` | yes | yes | yes | no |
| `GET /api/audit/events` | `audit:read` | yes | yes | no | no |
| `PUT /api/code-repository/assignment` | `code-repository:assign` | yes | yes | no | no |
| `DELETE /api/code-repository/assignment` | `code-repository:assign` | yes | yes | no | no |
| `POST /api/code-repository/collections` | `code-repository:connect` | yes | yes | yes | no |
| `GET /api/code-repository/connection` | `code-repository:read` | yes | yes | yes | no |
| `PUT /api/code-repository/connection` | `code-repository:connect` | yes | yes | yes | no |
| `DELETE /api/code-repository/connection` | `code-repository:connect` | yes | yes | yes | no |
| `GET /api/code-repository/evidence` | `code-repository:read` | yes | yes | yes | no |
| `PUT /api/code-repository/github-app/installation` | `code-repository:connect` | yes | yes | yes | no |
| `POST /api/code-repository/github-app/installations` | `code-repository:connect` | yes | yes | yes | no |
| `GET /api/code-repository/setup` | `code-repository:read` | yes | yes | yes | no |
| `GET /api/dashboard-reports/audit-readiness` | `dashboard:read` | yes | yes | no | no |
| `GET /api/dashboard-reports/export` | `dashboard:read` | yes | yes | no | no |
| `GET /api/dashboard-reports/portfolio` | `portfolio:read` | yes | no | no | no |
| `GET /api/dashboard-reports/score-history` | `dashboard:read` | yes | yes | no | no |
| `GET /api/dashboard-reports/summary` | `dashboard:read` | yes | yes | no | no |
| `GET /api/dashboard-reports/traceability/{framework}` | `traceability:read` | yes | no | no | no |
| `GET /api/dashboard-reports/traceability/{framework}/requirements/{requirementId}` | `traceability:read` | yes | no | no | no |
| `POST /api/external-surface/collections` | `external-surface:manage` | yes | yes | no | no |
| `GET /api/external-surface/evidence` | `external-surface:read` | yes | yes | no | no |
| `PUT /api/external-surface/hosts` | `external-surface:manage` | yes | yes | no | no |
| `GET /api/external-surface/monitoring` | `external-surface:read` | yes | yes | no | no |
| `PUT /api/external-surface/monitoring` | `external-surface:activate` | no | yes | no | no |
| `DELETE /api/external-surface/monitoring` | `external-surface:manage` | yes | yes | no | no |
| `GET /api/notifications` | `notification:read` | yes | yes | yes | no |
| `GET /api/notifications/portfolio` | `notification:read` | yes | yes | yes | no |
| `GET /api/notifications/portfolio/unread-count` | `notification:read` | yes | yes | yes | no |
| `POST /api/notifications/read-all` | `notification:edit` | yes | yes | yes | no |
| `GET /api/notifications/unread-count` | `notification:read` | yes | yes | yes | no |
| `POST /api/notifications/{id}/read` | `notification:edit` | yes | yes | yes | no |
| `GET /api/organization/access-review` | `member:read` | no | yes | no | no |
| `POST /api/organization/access-review` | `member:manage` | no | yes | no | no |
| `GET /api/organization/consultants` | `organization-summary:read` | yes | yes | yes | no |
| `GET /api/organization/invitations` | `member:read` | no | yes | no | no |
| `POST /api/organization/invitations` | `member:manage` | no | yes | no | no |
| `POST /api/organization/invitations/accept` | `invitation:accept` | no | no | no | yes |
| `POST /api/organization/invitations/preview` | `invitation:accept` | no | no | no | yes |
| `DELETE /api/organization/invitations/{invitationId}` | `member:manage` | no | yes | no | no |
| `GET /api/organization/members` | `member:read` | no | yes | no | no |
| `DELETE /api/organization/members/{memberId}` | `member:manage` | no | yes | no | no |
| `GET /api/organization/profile` | `organization:read` | yes | yes | no | no |
| `PUT /api/organization/profile` | `organization:edit` | yes | yes | no | no |
| `PATCH /api/organization/profile` | `organization:edit` | yes | yes | no | no |
| `POST /api/organization/registration` | `organization:register` | no | no | no | yes |
| `GET /api/organization/scope` | `organization:read` | yes | yes | no | no |
| `PUT /api/organization/scope/answers` | `organization:edit` | yes | yes | no | no |
| `PATCH /api/organization/scope/answers` | `organization:edit` | yes | yes | no | no |
| `PUT /api/organization/scope/qualification` | `organization:edit` | yes | yes | no | no |
| `GET /api/organization/summary` | `organization-summary:read` | yes | yes | yes | no |
| `GET /api/organization/tasks` | `task:manage` | no | yes | no | no |
| `GET /api/organization/tasks/mine` | `task:read` | no | yes | yes | no |
| `PATCH /api/organization/tasks/{taskId}` | `task:manage` | no | yes | no | no |
| `DELETE /api/organization/tasks/{taskId}` | `task:manage` | no | yes | no | no |
| `POST /api/organization/tasks/{taskId}/complete` | `task:read` | no | yes | yes | no |
| `POST /api/organization/tasks/{taskId}/remind` | `task:manage` | no | yes | no | no |
| `GET /api/plugins` | `plugins:read` | yes | yes | yes | yes |
| `GET /api/risk-assets/assets` | `asset:read` | yes | yes | yes | no |
| `POST /api/risk-assets/assets` | `asset:create` | no | yes | yes | no |
| `GET /api/risk-assets/assets/{assetId}` | `asset:read` | yes | yes | yes | no |
| `PUT /api/risk-assets/assets/{assetId}` | `asset:edit` | no | yes | yes | no |
| `PATCH /api/risk-assets/assets/{assetId}` | `asset:edit` | no | yes | yes | no |
| `DELETE /api/risk-assets/assets/{assetId}` | `asset:delete` | no | yes | no | no |
| `GET /api/risk-assets/export` | `asset:read` | yes | yes | yes | no |
| `GET /api/risk-assets/risk-matrix` | `risk:read` | yes | yes | no | no |
| `GET /api/risk-assets/risk-owners` | `risk:read` | yes | yes | no | no |
| `GET /api/risk-assets/risks` | `risk:read` | yes | yes | no | no |
| `POST /api/risk-assets/risks` | `risk:edit` | yes | no | no | no |
| `GET /api/risk-assets/risks/exposure-summary` | `risk:read` | yes | yes | no | no |
| `GET /api/risk-assets/risks/{riskId}` | `risk:read` | yes | yes | no | no |
| `PUT /api/risk-assets/risks/{riskId}` | `risk:edit` | yes | no | no | no |
| `PATCH /api/risk-assets/risks/{riskId}` | `risk:edit` | yes | no | no | no |
| `POST /api/risk-assets/risks/{riskId}/archive` | `risk:edit` | yes | no | no | no |
| `POST /api/risk-assets/risks/{riskId}/reopen` | `risk:edit` | yes | no | no | no |
| `POST /api/risk-assets/risks/{riskId}/scenario-draft` | `risk:edit` | yes | no | no | no |
| `POST /api/risk-assets/risks/{riskId}/treated` | `risk:edit` | yes | no | no | no |
| `GET /api/risk-assets/services` | `critical-service:read` | yes | yes | yes | no |
| `POST /api/risk-assets/services` | `critical-service:create` | no | yes | no | no |
| `GET /api/risk-assets/services/{serviceId}` | `critical-service:read` | yes | yes | yes | no |
| `PUT /api/risk-assets/services/{serviceId}` | `critical-service:edit` | no | yes | no | no |
| `PATCH /api/risk-assets/services/{serviceId}` | `critical-service:edit` | no | yes | no | no |
| `DELETE /api/risk-assets/services/{serviceId}` | `critical-service:delete` | no | yes | no | no |
| `GET /api/risk-assets/suggestions` | `asset:read` | yes | yes | yes | no |
| `POST /api/risk-assets/suggestions/assets/{id}/accept` | `asset:create` | no | yes | yes | no |
| `POST /api/risk-assets/suggestions/assets/{id}/dismiss` | `asset:create` | no | yes | yes | no |
| `POST /api/risk-assets/suggestions/risks/{id}/accept` | `risk:edit` | yes | no | no | no |
| `POST /api/risk-assets/suggestions/risks/{id}/dismiss` | `risk:edit` | yes | no | no | no |
| `POST /api/users/names` | `user:read` | yes | yes | yes | no |
| `GET /internal/me` (BFF only) | `session:read` | yes | yes | yes | yes |
<!-- rbac:generated:end -->

`POST`/`PUT /api/risk-assets/risks` with a non-empty `proposedActions` also adds actions to the roadmap (audited as
`roadmap.action.propose`), so it needs `roadmap:edit` as well as `risk:edit`, checked in code
(`core.access.Permissions`); without it, `403` and nothing is saved. Linking existing actions (`actionIds`) needs only
`risk:edit`.
