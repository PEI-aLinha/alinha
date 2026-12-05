import { describe, expect, it } from 'vitest'
import { ApiError } from '@alinha/plugin-sdk'
import { readJson, retryAfterSeconds } from './http'

const withRetryAfter = (value?: string) =>
  new Response(null, { status: 429, headers: value ? { 'Retry-After': value } : {} })

describe('retryAfterSeconds', () => {
  it('reads a delay in seconds', () => {
    expect(retryAfterSeconds(withRetryAfter('30'))).toBe(30)
  })

  it('reads an HTTP date as the seconds left', () => {
    const now = Date.parse('2026-12-02T10:00:00Z')
    expect(retryAfterSeconds(withRetryAfter('Wed, 02 Dec 2026 10:00:45 GMT'), now)).toBe(45)
  })

  it('is undefined without a readable header', () => {
    expect(retryAfterSeconds(withRetryAfter())).toBeUndefined()
    expect(retryAfterSeconds(withRetryAfter('soon'))).toBeUndefined()
  })
})

describe('readJson', () => {
  it('keeps Retry-After on the ApiError (alinha#219)', async () => {
    const error = await readJson(withRetryAfter('12'), '/x').catch((e: unknown) => e)
    expect(error).toBeInstanceOf(ApiError)
    expect((error as ApiError).retryAfter).toBe(12)
  })

  it.each([
    ['a plain-text 403 (CSRF)', 'Access Denied', 'text/plain', true],
    ['a 403 with an empty body', null, undefined, false],
    ['a Problem Details 403', '{"code":"FORBIDDEN"}', 'application/problem+json', false],
  ])('marks a foreign body on %s', async (_, body, type, foreign) => {
    const res = new Response(body, { status: 403, headers: type ? { 'Content-Type': type } : {} })
    const error = await readJson(res, '/x').catch((e: unknown) => e)
    expect((error as ApiError).hasForeignBody).toBe(foreign)
  })
})
