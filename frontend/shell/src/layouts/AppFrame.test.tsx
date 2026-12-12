import { useEffect, useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, screen, waitFor, within } from '@testing-library/react'
import { Bell } from 'lucide-react'
import { useHost, type FrontendPlugin, type HeaderBadge } from '@alinha/plugin-sdk'
import { ME_QUERY_KEY } from '../session/SessionGate'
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

  it('does not carry one button\'s hook state into another when the header changes under a mounted frame', async () => {
    const useFixedBadge = (initial: number) => (): HeaderBadge => ({ count: useState(initial)[0] })
    const plugin = bellPlugin(useFixedBadge(5))
    const bell = { ...plugin.nav![0]!, order: 1 }
    const alerts = { ...bell, path: 'alerts', label: 'Alertas', resource: 'session', order: 2, useBadge: useFixedBadge(9) }
    const { queryClient } = renderApp({
      url: '/org/acme/notifications',
      plugins: [{ ...plugin, nav: [bell, alerts] }],
      me: meFor('responsible', { permissions: PERMISSIONS }),
      api: async () => json({ status: 'UP' }),
    })
    await bells('Notificações: 5 por ler')

    const withoutBell = meFor('responsible', { permissions: PERMISSIONS.filter((p) => p !== 'notification:read') })
    act(() => { queryClient.setQueryData(ME_QUERY_KEY, withoutBell) })

    await waitFor(() => expect(screen.queryAllByRole('link', { name: /^Notificações/ })).toHaveLength(0))
    expect(screen.getAllByRole('link', { name: /^Alertas/ }).map((l) => l.getAttribute('aria-label'))).toEqual(Array(2).fill('Alertas: 9 por ler'))
  })
})

describe('AppFrame AI assistant (#350)', () => {
  const ASSISTANT = ['plugins:read', 'session:read', 'conversation:read', 'conversation:write']
  const EMPTY_LIST = { conversations: [] }

  function renderWithAssistant(url: string, role: 'responsible' | 'consultant', permissions: string[]) {
    return renderApp({
      url,
      plugins: [bellPlugin(() => ({}))],
      me: meFor(role, { permissions }),
      api: async (path) => (path.startsWith('/api/assistant/conversations') ? json(EMPTY_LIST) : json({ status: 'UP' })),
    })
  }

  const launchers = () => screen.getAllByRole('button', { name: 'Assistente IA' })

  it('shows the launcher in the side bar and the mobile header when the person may read conversations', async () => {
    renderWithAssistant('/org/acme/notifications', 'responsible', ASSISTANT)

    await screen.findByRole('heading', { name: 'Página' })
    expect(launchers()).toHaveLength(2)
    launchers().forEach((button) => expect(button).toHaveAttribute('aria-expanded', 'false'))
  })

  it('hides the launcher without conversation:read', async () => {
    renderWithAssistant('/org/acme/notifications', 'responsible', ['plugins:read', 'session:read'])

    await screen.findByRole('heading', { name: 'Página' })
    expect(screen.queryByRole('button', { name: 'Assistente IA' })).not.toBeInTheDocument()
  })

  it('opens and closes the chat, with one open state for both buttons', async () => {
    renderWithAssistant('/org/acme/notifications', 'responsible', ASSISTANT)
    await screen.findByRole('heading', { name: 'Página' })

    act(() => launchers()[0]!.click())

    expect(await screen.findByRole('dialog', { name: 'Assistente da aLinha' })).toBeInTheDocument()
    launchers().forEach((button) => expect(button).toHaveAttribute('aria-expanded', 'true'))

    act(() => screen.getByRole('button', { name: 'Fechar assistente' }).click())

    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Assistente da aLinha' })).not.toBeInTheDocument())
    launchers().forEach((button) => expect(button).toHaveAttribute('aria-expanded', 'false'))
  })

  it('is in the consultant\'s client area, but not on the portfolio', async () => {
    const { unmount } = renderWithAssistant('/portfolio/acme/notifications', 'consultant', [...ASSISTANT, 'conversation:review'])
    await waitFor(() => expect(launchers()).toHaveLength(2))
    unmount()

    renderWithAssistant('/portfolio/notifications', 'consultant', [...ASSISTANT, 'conversation:review', 'portfolio:read', 'notification:read'])
    await screen.findByRole('heading', { name: 'Página' })
    expect(screen.queryByRole('button', { name: 'Assistente IA' })).not.toBeInTheDocument()
  })

  it('lists the conversations waiting for the consultant on the portfolio, linking to the client', async () => {
    renderApp({
      url: '/portfolio',
      plugins: [bellPlugin(() => ({}))],
      me: meFor('consultant', { permissions: [...ASSISTANT, 'conversation:review', 'portfolio:read'] }),
      api: async (path) => (path === '/api/assistant/handoffs'
        ? json([{ conversationId: 'c9', organizationId: 'o-none', organizationName: 'Cliente X', reason: 'requested', handedOffAt: '2026-12-01T10:00:00Z' }])
        : json({ status: 'UP' })),
    })
    expect(await screen.findByRole('region', { name: 'Conversas à espera da equipa' })).toBeInTheDocument()
    expect(screen.getByText('Cliente X')).toBeInTheDocument()
  })
})

describe('AppFrame emphasised entry', () => {
  it('marks only «Assistente» in the side menu as emphasised, and it stays a link with the current page marked', async () => {
    renderApp({
      url: '/org/acme/assistant',
      plugins: [],
      me: meFor('responsible', { permissions: [...PERMISSIONS, 'conversation:read'] }),
      api: async () => json({ status: 'UP' }),
    })

    const link = (await screen.findAllByRole('link', { name: 'Assistente' }))[0]
    expect(link).toHaveAttribute('data-emphasis', 'assistant')
    expect(link).toHaveAttribute('aria-current', 'page')
    expect(link).toHaveClass('nav-glow')
  })
})
