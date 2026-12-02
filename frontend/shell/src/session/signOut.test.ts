import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { definePlugin } from '@alinha/plugin-sdk'
import { CVD_KEY, THEME_KEY } from '../appearance/appearanceModel'
import { login } from './login'
import { LOGOUT_PATH, signOut } from './signOut'

const plugin = (id: string, onSignOut?: () => void) => definePlugin({ id, name: id, routes: {}, onSignOut })

beforeEach(() => {
  document.cookie = 'XSRF-TOKEN=token'
})

afterEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  document.body.innerHTML = ''
  document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT'
})

describe('signOut', () => {
  it('forgets the login attempt, so coming back is not a login loop (alinha#221)', () => {
    login.go('/org/acme')
    expect(login.recentlyAttempted()).toBe(true)

    signOut([], vi.fn())

    expect(login.recentlyAttempted()).toBe(false)
  })

  it('clears every alinha key and keeps the appearance choices and other keys', () => {
    localStorage.setItem('alinha-registration-draft:u1', '{}')
    localStorage.setItem('alinha.something', 'x')
    localStorage.setItem(THEME_KEY, 'dark')
    localStorage.setItem(CVD_KEY, 'protanopia')
    localStorage.setItem('other-app', 'keep')
    sessionStorage.setItem('alinha.return-to', '/x')

    signOut([], vi.fn())

    expect(localStorage.getItem('alinha-registration-draft:u1')).toBeNull()
    expect(localStorage.getItem('alinha.something')).toBeNull()
    expect(localStorage.getItem(THEME_KEY)).toBe('dark')
    expect(localStorage.getItem(CVD_KEY)).toBe('protanopia')
    expect(localStorage.getItem('other-app')).toBe('keep')
    expect(sessionStorage.length).toBe(0)
  })

  it('lets each plugin clean up, even when another one fails', () => {
    const second = vi.fn()
    vi.spyOn(console, 'error').mockImplementation(() => {})

    signOut([plugin('a', () => { throw new Error('boom') }), plugin('b', second)], vi.fn())

    expect(second).toHaveBeenCalledOnce()
  })

  it('without the CSRF cookie keeps everything and reloads instead of posting', () => {
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT'
    localStorage.setItem('alinha-registration-draft:u1', '{}')
    login.go('/org/acme')
    const onSignOut = vi.fn()
    const submit = vi.fn()
    const reload = vi.fn()

    signOut([plugin('a', onSignOut)], submit, reload)

    expect(reload).toHaveBeenCalledOnce()
    expect(submit).not.toHaveBeenCalled()
    expect(onSignOut).not.toHaveBeenCalled()
    expect(localStorage.getItem('alinha-registration-draft:u1')).toBe('{}')
    expect(login.recentlyAttempted()).toBe(true)
  })

  it('posts to the BFF logout with the CSRF token', () => {
    document.cookie = 'XSRF-TOKEN=abc%3D'
    const submit = vi.fn()

    signOut([], submit)

    const form = submit.mock.calls[0][0] as HTMLFormElement
    expect(form.method).toBe('post')
    expect(new URL(form.action).pathname).toBe(LOGOUT_PATH)
    expect((form.elements.namedItem('_csrf') as HTMLInputElement).value).toBe('abc=')
  })
})
