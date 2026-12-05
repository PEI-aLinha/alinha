import { useEffect } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { screen, within } from '@testing-library/react'
import { Bell } from 'lucide-react'
import { useHost, type FrontendPlugin, type HeaderBadge } from '@alinha/plugin-sdk'
import { json, meFor, renderApp } from '../test-utils'

afterEach(() => vi.unstubAllGlobals())

const PERMISSIONS = ['plugins:read', 'session:read', 'notification:read', 'portfolio:read']

function Page() {
  return <h1>Página</h1>
}

/** A plugin with a bell in both areas whose badge is whatever `useBadge` returns. */
function bellPlugin(useBadge: () => HeaderBadge): FrontendPlugin {
  const bell = { path: 'notifications', label: 'Notificações', icon: Bell, resource: 'notification', placement: 'header' as const, useBadge }
  return {
    id: 'bell',
    name: 'Bell',
    routes: { client: [{ path: 'notifications', Component: Page }], portfolio: [{ path: 'notifications', Component: Page }] },
    nav: [{ ...bell, area: 'client' }, { ...bell, area: 'portfolio' }],
  }
}

function renderClient(useBadge: () => HeaderBadge) {
  return renderApp({
    url: '/org/acme/notifications',
    plugins: [bellPlugin(useBadge)],
    me: meFor('responsible', { permissions: PERMISSIONS }),
    api: async () => json({ status: 'UP' }),
  })
}

/** The bell's links (desktop side bar and mobile top bar): both always carry the same name. */
const bells = async (name: string | RegExp) => {
  await screen.findByRole('heading', { name: 'Página' })
  return screen.getAllByRole('link', { name })
}

describe('AppFrame header badge', () => {
  it.each([
    ['zero', { count: 0 }],
    ['no count yet', {}],
  ])('shows no badge for %s', async (_, badge: HeaderBadge) => {
    renderClient(() => badge)

    const links = await bells('Notificações')
    expect(links).toHaveLength(2)
    expect(screen.queryAllByTestId('header-badge')).toHaveLength(0)
  })

  it('shows the count and says it in the button\'s name', async () => {
    renderClient(() => ({ count: 3 }))

    const links = await bells('Notificações: 3 por ler')
    expect(links).toHaveLength(2)
    links.forEach((link) => expect(within(link).getByTestId('header-badge')).toHaveTextContent('3'))
  })

  it('shows "99+" above 99', async () => {
    renderClient(() => ({ count: 150 }))

    const links = await bells('Notificações: 150 por ler')
    links.forEach((link) => expect(within(link).getByTestId('header-badge')).toHaveTextContent('99+'))
  })

  it('shows no number when the count cannot be read, and says so', async () => {
    renderClient(() => ({ isError: true, count: 5 }))

    const links = await bells('Notificações (número por ler indisponível)')
    expect(links).toHaveLength(2)
    expect(screen.queryAllByTestId('header-badge')).toHaveLength(0)
  })

  it('announces the count in a polite live region, once', async () => {
    renderClient(() => ({ count: 4 }))

    await bells('Notificações: 4 por ler')
    const announced = screen.getAllByRole('status').filter((s) => s.textContent === 'Notificações: 4 por ler')
    expect(announced).toHaveLength(1)
    expect(announced[0]).toHaveAttribute('aria-live', 'polite')
  })

  it('reads the badge once per page, not once per copy of the header', async () => {
    let mounted = 0
    const useCountedBadge = (): HeaderBadge => {
      useEffect(() => {
        mounted += 1
        return () => { mounted -= 1 }
      }, [])
      return { count: 2 }
    }
    renderClient(useCountedBadge)

    expect(await bells('Notificações: 2 por ler')).toHaveLength(2)
    expect(mounted).toBe(1)
  })

  it('works in the consultant portfolio, where the host has no organization', async () => {
    const usePortfolioBadge = (): HeaderBadge => ({ count: useHost().organization === null ? 7 : 0 })
    renderApp({
      url: '/portfolio/notifications',
      plugins: [bellPlugin(usePortfolioBadge)],
      me: meFor('consultant', { permissions: PERMISSIONS }),
      api: async () => json([]),
    })

    expect(await bells('Notificações: 7 por ler')).toHaveLength(2)
  })
})
