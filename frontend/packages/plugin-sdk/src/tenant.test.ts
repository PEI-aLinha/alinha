import { describe, expect, it } from 'vitest'
import { TENANT_OVERRIDE, withTenant } from './tenant'

describe('withTenant', () => {
  it('sets the header and the symbol the shell reads, and keeps the rest of init', () => {
    const init = withTenant({ method: 'POST', headers: { 'X-Alinha-Tenant': 'forged', Accept: 'text/plain' } }, 't1')

    expect(init.method).toBe('POST')
    expect(new Headers(init.headers).get('X-Alinha-Tenant')).toBe('t1')
    expect(new Headers(init.headers).get('Accept')).toBe('text/plain')
    expect((init as unknown as Record<symbol, string>)[TENANT_OVERRIDE]).toBe('t1')
  })
})
