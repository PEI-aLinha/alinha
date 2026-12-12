/**
 * A per-call tenant for `host.api`: the shell's `createApi` reads this symbol from the call's `init` and sends that
 * organization in `X-Alinha-Tenant` instead of the active one (none, in the portfolio area). It is a symbol, so a
 * header a plugin passes in `init` never changes the tenant. The backend still checks the tenant against the token's
 * `tenants` claim (ADR 0002), so a wrong value is a 403, never another client's data.
 */
export const TENANT_OVERRIDE = Symbol.for('alinha.tenantOverride')

/**
 * `init` for one call made for `tenantId` instead of the active organization. Use it only with an id taken from
 * `useHost().organizations` (the session's own list), never from user text, a URL or a response body.
 */
export function withTenant(init: RequestInit, tenantId: string): RequestInit {
  const headers = new Headers(init.headers)
  headers.set('X-Alinha-Tenant', tenantId)
  return { ...init, headers, [TENANT_OVERRIDE]: tenantId } as RequestInit
}
