import { afterEach, describe, expect, it, vi } from 'vitest'
import { definePlugin } from '@alinha/plugin-sdk'
import { login } from './login'
import { LOGOUT_PATH, signOut } from './signOut'

const plugin = (id: string, onSignOut?: () => void) => definePlugin({ id, name: id, routes: {}, onSignOut })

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

  it('clears every alinha key and keeps the others', () => {
    localStorage.setItem('alinha-registration-draft:u1', '{}')
    localStorage.setItem('alinha.appearance', 'dark')
    localStorage.setItem('other-app', 'keep')
    sessionStorage.setItem('alinha.return-to', '/x')

    signOut([], vi.fn())

    expect(localStorage.getItem('alinha-registration-draft:u1')).toBeNull()
    expect(localStorage.getItem('other-app')).toBe('keep')
    expect(sessionStorage.length).toBe(0)
  })

  it('lets each plugin clean up, even when another one fails', () => {
    const second = vi.fn()
    vi.spyOn(console, 'error').mockImplementation(() => {})

    signOut([plugin('a', () => { throw new Error('boom') }), plugin('b', second)], vi.fn())

    expect(second).toHaveBeenCalledOnce()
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
