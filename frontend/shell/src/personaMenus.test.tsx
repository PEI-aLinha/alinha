// Each persona's menu with the real plugins (plugins.generated.ts), against the prototype's menus
// (frontend-prototype src/app/layouts.tsx) — alinha#209.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import type { RouteObject } from 'react-router'
import type { Area, NavItem, RouteHandle } from '@alinha/plugin-sdk'
import { plugins } from './plugins.generated'
import rbac from '../../../docs/rbac.md?raw'
import { json, meFor, renderApp } from './test-utils'

afterEach(() => vi.unstubAllGlobals())

/**
 * What GET /api/me lists for each role, read from the permission catalogue in docs/rbac.md, which RbacDocTest keeps
 * generated from the backend's grants.
 */
const CATALOGUE = rbac.slice(rbac.indexOf('### Permission catalogue'), rbac.indexOf('### Endpoint'))
const ROLE_COLUMNS = ['consultant', 'responsible', 'analyst', 'registrant'] as const

function grants(role: (typeof ROLE_COLUMNS)[number]): string[] {
  const column = ROLE_COLUMNS.indexOf(role) + 2
  return CATALOGUE.split('\n')
    .filter((line) => line.startsWith('| `'))
    .map((line) => line.split('|').map((cell) => cell.trim()))
    .filter((cells) => cells[column] === 'yes')
    .map((cells) => cells[1].replaceAll('`', ''))
}

const analyst = meFor('analyst', { permissions: grants('analyst') })
const responsible = meFor('responsible', { permissions: grants('responsible') })
const consultant = meFor('consultant', { permissions: grants('consultant') })
const registrant = meFor('registrant', { permissions: grants('registrant'), organizations: [] })

// The URL changes before the layout renders: wait for the menu, not just the address.
const navLabels = async () =>
  within(await screen.findByRole('navigation', { name: 'Navegação principal' }))
    .getAllByRole('link')
    .map((l) => l.textContent)

const up = async () => json({ status: 'UP' })

describe('each persona sees the menu of the prototype', () => {
  it('analyst: only their tasks, the assets and the integrations', async () => {
    const { router } = renderApp({ url: '/org/acme', plugins, me: analyst, api: up })
    // The first entry is the analyst's home.
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/tasks'))
    expect(await navLabels()).toEqual(['Assistente', 'As minhas tarefas', 'Ativos', 'Integrações'])
  })

  it('analyst: opening the assessment shows the "no access" page, without calling its API', async () => {
    const { calls } = renderApp({ url: '/org/acme/assessment', plugins, me: analyst, api: up })
    expect(await screen.findByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).toBeInTheDocument()
    expect(calls.some((c) => c.url.includes('/assessment/'))).toBe(false)
  })

  it('analyst: opens the question a task delegates to them, through its own endpoint only', async () => {
    const { calls } = renderApp({ url: '/org/acme/assessment/a1/questions/q1', plugins, me: analyst, api: async () => json({}, 404) })
    await waitFor(() => expect(calls.some((c) => c.url.endsWith('/assessment/assessments/a1/assigned-questions/q1'))).toBe(true))
    expect(calls.some((c) => c.url.endsWith('/assessment/assessments/a1'))).toBe(false)
    expect(screen.queryByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).not.toBeInTheDocument()
  })

  it('Designated Officer: the same question page loads the whole assessment', async () => {
    const { calls } = renderApp({ url: '/org/acme/assessment/a1/questions/q1', plugins, me: responsible, api: async () => json({}, 404) })
    await waitFor(() => expect(calls.some((c) => c.url.endsWith('/assessment/assessments/a1'))).toBe(true))
    expect(screen.queryByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).not.toBeInTheDocument()
  })

  it('Designated Officer: the organization pages, without the analyst-only ones the platform can hide', async () => {
    const { router } = renderApp({ url: '/org/acme', plugins, me: responsible, api: up })
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/dashboard'))
    // Prototype: Início, Âmbito regulatório, Avaliação, Resultados e roadmap, Ativos, Riscos, Integrações, Equipa,
    // Definições. "Organização" holds the scope and settings; «Roadmap» is the roadmap, readable once validated (RF22).
    // "As minhas tarefas" is analyst-only in the prototype, but a Designated Officer holds task:read and every
    // analyst permission, so no permission can hide it until the grants change (alinha#223).
    expect(await navLabels()).toEqual([
      'Assistente', 'Início', 'Pronto para auditoria', 'As minhas tarefas', 'Âmbito regulatório', 'Avaliação', 'Roadmap', 'Ativos', 'Riscos', 'Integrações', 'Equipa', 'Definições',
    ])
  })

  it('consultant: the assistant leads the portfolio menu, above the client list', async () => {
    renderApp({ url: '/portfolio', plugins, me: consultant, api: up })

    const labels = await navLabels()

    expect(labels[0]).toBe('Assistente')
    expect(labels.indexOf('Carteira de clientes')).toBeGreaterThan(0)
  })

  it('consultant: the client pages of the portfolio', async () => {
    const { router } = renderApp({ url: '/portfolio/acme', plugins, me: consultant, api: up })
    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme/dashboard'))
    // Prototype: Visão geral, Resultados e roadmap, Ativos, Riscos, Evidências automáticas, Histórico.
    // "Revisão" is the consultant's review of the assessment: the AI's roadmap suggestions (assessment FR21, FR22).
    expect(await navLabels()).toEqual([
      'Assistente', 'Carteira de clientes', 'Painel da carteira', 'Fila de revisão', 'Visão geral', 'Pronto para auditoria', 'Calendário', 'Revisão', 'Roadmap', 'Rastreabilidade', 'Ativos', 'Riscos', 'Integrações', 'Histórico',
    ])
  })
})

/** The header's bell: every link named "Notificações" (desktop sidebar top and mobile header) and where it goes. */
const bellTargets = async () =>
  (await screen.findAllByRole('link', { name: 'Notificações' })).map((l) => l.getAttribute('href'))

describe('every persona has the notifications bell in the header, not in the side menu', () => {
  it.each([
    ['analyst', analyst],
    ['Designated Officer', responsible],
  ])('%s: the bell opens their notifications in the organization', async (_, me) => {
    renderApp({ url: '/org/acme', plugins, me, api: up })
    const targets = await bellTargets()
    expect(targets.length).toBeGreaterThan(0)
    expect(new Set(targets)).toEqual(new Set(['/org/acme/notifications']))
    expect(await navLabels()).not.toContain('Notificações')
  })

  it('consultant: the bell opens their notifications across clients', async () => {
    renderApp({ url: '/portfolio/acme', plugins, me: consultant, api: up })
    expect(new Set(await bellTargets())).toEqual(new Set(['/portfolio/notifications']))
    expect(await navLabels()).not.toContain('Notificações')
  })

  it('the bell shows and says how many notices are unread', async () => {
    const api = async (path: string) => json(path.endsWith('/notifications/unread-count') ? { unread: 3 } : { status: 'UP' })
    renderApp({ url: '/org/acme', plugins, me: responsible, api })
    const bells = await screen.findAllByRole('link', { name: 'Notificações: 3 por ler' })
    expect(bells.length).toBeGreaterThan(0)
    expect(bells[0]).toHaveTextContent('3')
  })

  it('consultant: the bell counts the unread notices across clients', async () => {
    const api = async (path: string) =>
      json(path.endsWith('/notifications/portfolio/unread-count') ? { unread: 120 } : { status: 'UP' })
    renderApp({ url: '/portfolio', plugins, me: consultant, api })
    const bells = await screen.findAllByRole('link', { name: 'Notificações: 120 por ler' })
    expect(bells[0]).toHaveTextContent('99+')
  })

  it('consultant: the notifications page opens', async () => {
    renderApp({ url: '/portfolio/notifications', plugins, me: consultant, api: up })
    expect(await screen.findByRole('heading', { level: 1, name: 'Notificações' })).toBeInTheDocument()
  })
})

/** The only pages a brand-new account can open: a typo in their permission would turn every signup away. */
describe('onboarding pages', () => {
  const NO_ACCESS = { level: 1, name: 'Não tem acesso a esta página' } as const

  it.each([
    ['organization', 'Registe a sua organização'],
    // Opened without a token, the page says the link is incomplete: it is the plugin's page all the same.
    ['invitation', 'Este link de convite não está completo'],
  ])('a new account opens /onboarding/%s', async (path, heading) => {
    renderApp({ url: `/onboarding/${path}`, plugins, me: registrant, api: up })
    expect(await screen.findByRole('heading', { level: 1, name: heading })).toBeInTheDocument()
  })

  it.each([
    ['organization', 'organization:register'],
    ['invitation', 'invitation:accept'],
  ])('/onboarding/%s is closed to a new account without %s', async (path, permission) => {
    const me = { ...registrant, permissions: registrant.permissions.filter((p) => p !== permission) }
    renderApp({ url: `/onboarding/${path}`, plugins, me, api: up })
    expect(await screen.findByRole('heading', NO_ACCESS)).toBeInTheDocument()
  })

  it('an analyst is sent from the registration to their tasks', async () => {
    const { router } = renderApp({ url: '/onboarding/organization', plugins, me: analyst, api: async () => json([]) })
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/tasks'))
    expect(screen.queryByRole('heading', { level: 1, name: 'Registe a sua organização' })).not.toBeInTheDocument()
  })
})

/**
 * Pages every role of their area may open, so they name no permission. Anything else without a `resource` would
 * show to every role of the area (alinha#209).
 */
const OPEN_TO_EVERY_ROLE = new Set([
  // Serves the Designated Officer (`assessment:answer`) and the analyst (`assessment:answer-assigned`), and a route
  // takes one permission: the page picks the view and the endpoints enforce it (assessment#37).
  'assessment client assessment/:assessmentId/questions/:questionId',
])

const AREAS: Area[] = ['client', 'consultant', 'portfolio', 'onboarding']

/** `resource:action` as `can` reads it (no action means `read`); undefined without a resource. */
const gate = (resource?: string, action?: string) => (resource ? `${resource}:${action ?? 'read'}` : undefined)

/** Every route that shows a page, with the permission it or a parent route asks for. */
function pages(routes: readonly RouteObject[], inherited?: string, prefix = ''): { path: string; gate?: string }[] {
  return routes.flatMap((route) => {
    const handle = route.handle as RouteHandle | undefined
    const own = gate(handle?.resource, handle?.action) ?? inherited
    const path = [prefix, route.path].filter(Boolean).join('/')
    const page = route.Component || route.element || route.lazy ? [{ path, gate: own }] : []
    return [...page, ...pages(route.children ?? [], own, path)]
  })
}

describe('every plugin page and menu entry names the permission that opens it', () => {
  const unguardedRoutes = plugins.flatMap((plugin) =>
    AREAS.flatMap((area) =>
      pages(plugin.routes[area] ?? []).filter((p) => !p.gate).map((p) => `${plugin.id} ${area} ${p.path}`),
    ),
  )
  const unguardedNav = plugins.flatMap((plugin) =>
    (plugin.nav ?? []).filter((n: NavItem) => !n.resource).map((n) => `${plugin.id} ${n.area} ${n.path}`),
  )

  it('routes', () => {
    expect(unguardedRoutes.filter((r) => !OPEN_TO_EVERY_ROLE.has(r))).toEqual([])
  })

  it('menu entries', () => {
    expect(unguardedNav.filter((r) => !OPEN_TO_EVERY_ROLE.has(r))).toEqual([])
  })

  it('each menu entry asks for the same permission as the page it opens', () => {
    const mismatched = plugins.flatMap((plugin) =>
      (plugin.nav ?? []).flatMap((entry: NavItem) => {
        const route = pages(plugin.routes[entry.area] ?? []).find((p) => p.path === entry.path)
        const entryGate = gate(entry.resource, entry.action)
        return route && route.gate === entryGate ? [] : [`${plugin.id} ${entry.area} ${entry.path}: ${entryGate} / ${route?.gate}`]
      }),
    )
    expect(mismatched).toEqual([])
  })

  it('keeps the allow-list current', () => {
    expect([...OPEN_TO_EVERY_ROLE].filter((r) => !unguardedRoutes.includes(r) && !unguardedNav.includes(r))).toEqual([])
  })
})
