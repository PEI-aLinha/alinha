import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { cleanup, fireEvent, screen, within } from '@testing-library/react'
import { definePlugin } from '@alinha/plugin-sdk'
import { plugins as generatedPlugins } from '../plugins.generated'
import { signOut } from '../session/signOut'
import { json, meFor, renderApp } from '../test-utils'

vi.mock('../session/signOut', () => ({ signOut: vi.fn() }))

const REAUTH_KEY = 'alinha.reauthenticated-at'

const plugins = [
  definePlugin({
    id: 'test',
    name: 'Test',
    routes: { onboarding: [{ path: 'registration', Component: () => <h1>Registar a organização</h1> }] },
  }),
]

const registrant = () => meFor('registrant', { organizations: [], permissions: ['organization:register'] })

/** A native, focusable button: Tab reaches it and Enter or Space presses it. */
function expectKeyboardReachable(button: HTMLElement) {
  expect(button.tagName).toBe('BUTTON')
  expect(button.tabIndex).toBeGreaterThanOrEqual(0)
  expect((button as HTMLButtonElement).disabled).toBe(false)
  button.focus()
  expect(document.activeElement).toBe(button)
}

describe('OnboardingLayout sign-out (#191)', () => {
  beforeEach(() => {
    vi.stubGlobal('matchMedia', vi.fn(() => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} })))
  })

  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.mocked(signOut).mockClear()
    window.sessionStorage.removeItem(REAUTH_KEY)
  })

  it('offers "Terminar sessão" in the account menu of the onboarding header', async () => {
    renderApp({ url: '/onboarding/registration', plugins, me: registrant(), api: () => json({}) })
    await screen.findByRole('heading', { name: 'Registar a organização' })

    const trigger = screen.getByRole('button', { name: 'Rui Santos: conta e aparência' })
    expectKeyboardReachable(trigger)
    fireEvent.click(trigger)
    const item = await screen.findByRole('button', { name: 'Terminar sessão' })
    expectKeyboardReachable(item)
    fireEvent.click(item)

    expect(signOut).toHaveBeenCalledOnce()
    expect(signOut).toHaveBeenCalledWith(generatedPlugins)
  })

  it('lets someone stuck on "Quase pronto" sign out', async () => {
    window.sessionStorage.setItem(REAUTH_KEY, String(Date.now()))
    renderApp({ url: '/onboarding/registration', plugins, me: registrant(), api: () => json({}) })
    await screen.findByRole('heading', { name: 'Quase pronto' })

    const button = within(screen.getByRole('main')).getByRole('button', { name: 'Terminar sessão' })
    expectKeyboardReachable(button)
    fireEvent.click(button)

    expect(signOut).toHaveBeenCalledOnce()
    expect(signOut).toHaveBeenCalledWith(generatedPlugins)
  })
})

