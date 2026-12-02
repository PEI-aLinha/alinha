#!/usr/bin/env node
// Regression checks for the local dev environment (issue #5): the Keycloak realm
// contract and the compose file. Run in CI: node scripts/check-dev-env.mjs
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (path) => readFileSync(join(root, path), "utf8");
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

const realm = JSON.parse(read("deploy/keycloak/alinha-realm.json"));
assert.equal(realm.realm, "alinha");
assert.equal(realm.internationalizationEnabled, true, "login UI translations must be enabled");
assert.ok(realm.supportedLocales.includes("pt"), "European Portuguese must be supported");
assert.equal(realm.defaultLocale, "pt", "login UI must default to European Portuguese");

const roles = new Set(realm.roles.realm.map((role) => role.name));
for (const role of ["consultant", "responsible", "analyst"]) {
  assert.ok(roles.has(role), `realm role ${role} is missing`);
}

const client = realm.clients.find((c) => c.clientId === "bff");
assert.ok(client, "client bff is missing");
assert.equal(client.publicClient, false);
assert.ok(client.defaultClientScopes.includes("roles"), "bff must request the roles scope");

const mapper = (name) => client.protocolMappers.find((m) => m.name === name);
assert.equal(mapper("alinha-api audience")?.config["included.custom.audience"], "alinha-api");
for (const [name, attribute, multivalued] of [
  ["tenant_id", "tenant_id", "false"],
  ["tenants", "tenants", "true"],
]) {
  const found = mapper(name);
  assert.ok(found, `protocol mapper ${name} is missing`);
  assert.equal(found.config["access.token.claim"], "true");
  // The ID token goes into the logout URL (id_token_hint): keep the client list out of browser history.
  assert.equal(found.config["id.token.claim"], "false", `${name} must not be in the ID token`);
  assert.equal(found.config["user.attribute"], attribute);
  assert.equal(found.config.multivalued, multivalued);
}

const otp = realm.requiredActions.find((action) => action.alias === "CONFIGURE_TOTP");
assert.ok(otp?.enabled && otp.defaultAction, "CONFIGURE_TOTP must be enabled by default");

// Tenant claims drive RNF03 isolation, so users must never be able to edit them.
const profileComponent = realm.components?.["org.keycloak.userprofile.UserProfileProvider"]?.[0];
assert.ok(profileComponent, "declarative user profile is missing");
const profile = JSON.parse(profileComponent.config["kc.user.profile.config"][0]);
assert.equal(profile.unmanagedAttributePolicy, undefined, "unmanaged attributes must stay disabled for users");
for (const [name, multivalued] of [
  ["tenant_id", false],
  ["tenants", true],
]) {
  const attribute = profile.attributes.find((a) => a.name === name);
  assert.ok(attribute, `user profile attribute ${name} is missing`);
  assert.deepEqual(attribute.permissions, { view: ["admin"], edit: ["admin"] }, `${name} must be admin-only`);
  assert.equal(attribute.multivalued, multivalued, `${name} has the wrong cardinality`);
}

// Consultants get their role from the group that ConsultantAssigner lists, not directly.
const consultants = realm.groups?.find((g) => g.path === "/consultants");
assert.ok(consultants?.realmRoles?.includes("consultant"), "group /consultants must grant the consultant role");
const groupRoles = new Map(realm.groups.map((g) => [g.path, g.realmRoles ?? []]));
const effectiveRoles = (user) => [...(user.realmRoles ?? []), ...(user.groups ?? []).flatMap((g) => groupRoles.get(g) ?? [])];

const users = new Map(realm.users.map((user) => [user.username, user]));
const expected = {
  "rui.santos@compagueda.pt": { role: "responsible", claim: "tenant_id" },
  "pedro.almeida@tiagueda.pt": { role: "analyst", claim: "tenant_id" },
  "marta.ferreira@alinha.pt": { role: "consultant", claim: "tenants" },
  "joao.pereira@alinha.pt": { role: "consultant", claim: "tenants" },
};
for (const [username, { role, claim }] of Object.entries(expected)) {
  const user = users.get(username);
  assert.ok(user, `user ${username} is missing`);
  assert.ok(effectiveRoles(user).includes(role), `${username} must have role ${role}`);
  assert.ok(user.requiredActions.includes("CONFIGURE_TOTP"), `${username} must configure OTP`);
  const tenants = user.attributes?.[claim];
  assert.ok(Array.isArray(tenants) && tenants.length > 0, `${username} needs a ${claim} attribute`);
  for (const tenant of tenants) assert.match(tenant, UUID, `${username} has an invalid ${claim}`);
  const other = claim === "tenant_id" ? "tenants" : "tenant_id";
  assert.equal(user.attributes?.[other], undefined, `${username} must not have ${other}`);
}
assert.equal(users.get("marta.ferreira@alinha.pt").attributes.tenants.length, 12);
assert.equal(users.get("joao.pereira@alinha.pt").attributes.tenants.length, 1);

assert.equal(realm.smtpServer.host, "mailpit");
const compose = JSON.parse(
  // Dev check: it runs the developer's own `docker` from PATH on purpose.
  execFileSync("docker", ["compose", "-f", "deploy/docker-compose.dev.yml", "config", "--format", "json"], { // NOSONAR
    cwd: root,
    encoding: "utf8",
  }),
);
for (const service of ["postgres", "redis", "keycloak", "mailpit"]) {
  assert.ok(compose.services[service], `compose service ${service} is missing`);
}
assert.deepEqual(
  compose.services.mailpit.ports.map((port) => `${port.host_ip}:${port.published}:${port.target}`).sort(),
  ["127.0.0.1:1025:1025", "127.0.0.1:8025:8025"],
  "Mailpit must publish SMTP and UI ports on loopback",
);
for (const [name, service] of Object.entries(compose.services)) {
  for (const port of service.ports ?? []) {
    assert.equal(port.host_ip, "127.0.0.1", `${name} must bind to loopback only`);
  }
}
assert.ok(compose.services.keycloak.depends_on?.mailpit, "Keycloak must start after Mailpit");
assert.ok(existsSync(join(root, "deploy/.env.example")), "deploy/.env.example is missing");

console.log("dev environment checks passed");
