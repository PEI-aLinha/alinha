import { describe, expect, it, vi } from 'vitest'
import { ApiError } from '@alinha/plugin-sdk'
import { createSessionRefresh, isTenantForbidden } from './refresh'

describe('isTenantForbidden', () => {
  it('is a 403 TENANT_FORBIDDEN', () => {
    expect(isTenantForbidden(new ApiError(403, '/x', undefined, { code: 'TENANT_FORBIDDEN' }))).toBe(true)
  })

  it('is a 403 without a Problem code, as the app answered before Problem Details', () => {
    expect(isTenantForbidden(new ApiError(403, '/x'))).toBe(true)
    expect(isTenantForbidden(new ApiError(403, '/x', undefined, { title: 'Forbidden' }))).toBe(true)
  })

  it('is not a 403 for another reason (a missing permission, the CSRF token)', () => {
    expect(isTenantForbidden(new ApiError(403, '/x', undefined, { code: 'FORBIDDEN' }))).toBe(false)
    expect(isTenantForbidden(new ApiError(403, '/x', undefined, { code: 'CSRF_INVALID' }))).toBe(false)
  })

  it('is not another status or error', () => {
    expect(isTenantForbidden(new ApiError(404, '/x'))).toBe(false)
    expect(isTenantForbidden(new ApiError(401, '/x'))).toBe(false)
    expect(isTenantForbidden(new Error('boom'))).toBe(false)
  })
})

describe('createSessionRefresh', () => {
  const setup = (refreshAnswer: () => Promise<unknown> = async () => undefined) => {
    let time = 1_000_000
    const refresh = vi.fn(refreshAnswer)
    const reloadSession = vi.fn(async () => undefined)
    const run = createSessionRefresh({ refresh, reloadSession, cooldownMs: 30_000, now: () => time })
    return { refresh, reloadSession, run, advance: (ms: number) => { time += ms } }
  }

  it('refreshes the token, then reloads the session', async () => {
    const order: string[] = []
    const { refresh, reloadSession, run } = setup(async () => { order.push('refresh') })
    reloadSession.mockImplementation(async () => { order.push('reload') })
    await run()
    expect(refresh).toHaveBeenCalledTimes(1)
    expect(order).toEqual(['refresh', 'reload'])
  })

  it('refreshes once for a burst of refusals (several queries at once)', async () => {
    const { refresh, reloadSession, run } = setup()
    await Promise.all([run(), run(), run()])
    expect(refresh).toHaveBeenCalledTimes(1)
    expect(reloadSession).toHaveBeenCalledTimes(1)
  })

  /** A 403 the fresh token does not fix (e.g. a page that keeps asking) must not turn into a refresh loop. */
  it('does not refresh again within the cooldown, and does after it', async () => {
    const { refresh, run, advance } = setup()
    await run()
    advance(29_000)
    await run()
    expect(refresh).toHaveBeenCalledTimes(1)
    advance(2_000)
    await run()
    expect(refresh).toHaveBeenCalledTimes(2)
  })

  /** A refused refresh ends the BFF session: reloading /api/me answers 401 and SessionGate goes to the login. */
  it('reloads the session even when the refresh fails', async () => {
    const { reloadSession, run } = setup(async () => { throw new Error('network') })
    await expect(run()).resolves.toBeUndefined()
    expect(reloadSession).toHaveBeenCalledTimes(1)
  })
})
