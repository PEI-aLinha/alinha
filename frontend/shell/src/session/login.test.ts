import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { isSafeReturnPath, login, LOGIN_PATH } from './login'

describe('login', () => {
  const assign = vi.fn()

  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    vi.stubGlobal('location', { ...window.location, assign, pathname: '/org/acme/assets', search: '?f=1', hash: '#top' })
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    assign.mockReset()
  })

  it('goes to the BFF login and remembers the current page', () => {
    login.go()
    expect(assign).toHaveBeenCalledWith(LOGIN_PATH)
    expect(login.returnPath()).toBe('/org/acme/assets?f=1#top')
    expect(login.recentlyAttempted()).toBe(true)
  })

  it('opens the registration page for an onboarding page, which only a new account needs (ADR 0007)', () => {
    login.go('/onboarding/invitation#secret')
    expect(assign).toHaveBeenCalledWith(`${LOGIN_PATH}?signup`)
    expect(login.returnPath()).toBe('/onboarding/invitation#secret')
  })

  it('opens the login page for any other page', () => {
    login.go('/onboardingx')
    expect(assign).toHaveBeenCalledWith(LOGIN_PATH)
  })

  it('does not remember the home page or unsafe addresses', () => {
    login.go('/')
    expect(login.returnPath()).toBeNull()
    login.go('//evil.example/x')
    expect(login.returnPath()).toBeNull()
  })

  it('forgets an older return address when the new login goes home', () => {
    login.go('/onboarding/organization')
    login.go('/')
    expect(login.returnPath()).toBeNull()
  })

  it('keeps the address for another tab, where a login can end (e.g. the email verification link)', () => {
    login.go('/onboarding/invitation#secret')
    sessionStorage.clear()
    expect(login.returnPath()).toBe('/onboarding/invitation#secret')
  })

  it('forgets a saved address after 30 minutes', () => {
    login.go('/onboarding/invitation#secret')
    expect(login.returnPath(Date.now() + 29 * 60_000)).toBe('/onboarding/invitation#secret')
    expect(login.returnPath(Date.now() + 31 * 60_000)).toBeNull()
  })

  it('ignores a saved address it cannot read', () => {
    localStorage.setItem('alinha.return-to', 'not json')
    expect(login.returnPath()).toBeNull()
    localStorage.setItem('alinha.return-to', JSON.stringify({ path: '//evil.example', at: Date.now() }))
    expect(login.returnPath()).toBeNull()
  })

  it('forgets an attempt after one minute', () => {
    login.go()
    expect(login.recentlyAttempted(Date.now() + 59_000)).toBe(true)
    expect(login.recentlyAttempted(Date.now() + 61_000)).toBe(false)
  })

  it('clears the attempt and the return address once the session is active', () => {
    login.go()
    login.succeeded()
    expect(login.recentlyAttempted()).toBe(false)
    expect(login.returnPath()).toBeNull()
  })

  it('reset() only forgets the attempt', () => {
    login.go()
    login.reset()
    expect(login.recentlyAttempted()).toBe(false)
    expect(login.returnPath()).toBe('/org/acme/assets?f=1#top')
  })

  it('works without sessionStorage or localStorage (e.g. blocked by the browser)', () => {
    vi.spyOn(window, 'sessionStorage', 'get').mockImplementation(() => { throw new Error('blocked') })
    vi.spyOn(window, 'localStorage', 'get').mockImplementation(() => { throw new Error('blocked') })
    expect(() => login.go()).not.toThrow()
    expect(login.recentlyAttempted()).toBe(false)
    expect(login.returnPath()).toBeNull()
    expect(() => login.succeeded()).not.toThrow()
    vi.restoreAllMocks()
  })
})

describe('isSafeReturnPath', () => {
  it('accepts same-origin paths only', () => {
    expect(isSafeReturnPath('/portfolio')).toBe(true)
    expect(isSafeReturnPath('//evil.example')).toBe(false)
    expect(isSafeReturnPath('/\\evil.example')).toBe(false)
    expect(isSafeReturnPath('https://evil.example')).toBe(false)
    expect(isSafeReturnPath('')).toBe(false)
    expect(isSafeReturnPath(null)).toBe(false)
  })
})
