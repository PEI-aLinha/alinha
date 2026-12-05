// Each persona's menu with the real plugins (plugins.generated.ts), against the prototype's menus
// (frontend-prototype src/app/layouts.tsx) — alinha#209.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import type { RouteObject } from 'react-router'
import type { Area, NavItem, RouteHandle } from '@alinha/plugin-sdk'
import { plugins } from './plugins.generated'
import { json, meFor, renderApp } from './test-utils'

afterEach(() => vi.unstubAllGlobals())

/**
 * What GET /api/me lists for each role: the grants in each plugin's `rolePermissions` (backend `*Plugin.kt`) and in
 * the core's `CorePermissions` (docs/rbac.md). Update them when a grant changes there.
 */
const EVERY_ROLE = ['plugins:read', 'session:read']
/** Each person's own notices (notifications plugin): every role with an organization. */
const NOTICES = ['notification:read', 'notification:edit']
const ANALYST = [
  ...EVERY_ROLE, ...NOTICES,
  'assessment:read', 'assessment:answer',
  'organization:read', 'task:read',
  'asset:read', 'asset:create', 'asset:edit', 'critical-service:read',
  'code-repository:read', 'code-repository:connect',
  'external-surface:read',
]
const RESPONSIBLE = [
  ...EVERY_ROLE, ...NOTICES, 'audit:read',
  'assessment:read', 'assessment:start', 'assessment:answer', 'assessment:submit',
  'organization:read', 'organization:edit', 'task:read', 'member:read', 'member:manage',
  'asset:read', 'asset:create', 'asset:edit', 'asset:delete',
  'critical-service:read', 'critical-service:create', 'critical-service:edit', 'critical-service:delete', 'risk:read',
  'code-repository:read', 'code-repository:connect', 'code-repository:assign',
  'external-surface:read', 'external-surface:manage', 'external-surface:activate',
]
const CONSULTANT = [
  ...EVERY_ROLE, ...NOTICES, 'audit:read',
  'assessment:read', 'assessment:review',
  'organization:read', 'organization:edit',
  'portfolio:read', 'traceability:read',
  'asset:read', 'critical-service:read', 'risk:read', 'risk:edit',
  'code-repository:read', 'code-repository:connect', 'code-repository:assign',
  'external-surface:read', 'external-surface:manage',
]

const analyst = meFor('analyst', { permissions: ANALYST })
const responsible = meFor('responsible', { permissions: RESPONSIBLE })
const consultant = meFor('consultant', { permissions: CONSULTANT })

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
    expect(await navLabels()).toEqual(['As minhas tarefas', 'Ativos', 'Integrações'])
  })

  it('analyst: opening the assessment shows the "no access" page, without calling its API', async () => {
    const { calls } = renderApp({ url: '/org/acme/assessment', plugins, me: analyst, api: up })
    expect(await screen.findByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).toBeInTheDocument()
    expect(calls.some((c) => c.url.includes('/assessment/'))).toBe(false)
  })

  it('analyst: still opens the question a task delegates to them', async () => {
    const { calls } = renderApp({ url: '/org/acme/assessment/a1/questions/q1', plugins, me: analyst, api: async () => json({}, 404) })
    // The page itself loads the assessment: the shell let it through.
    await waitFor(() => expect(calls.some((c) => c.url.includes('/assessment/assessments/a1'))).toBe(true))
    expect(screen.queryByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).not.toBeInTheDocument()
  })

  it('Designated Officer: the organization pages, without the analyst-only ones the platform can hide', async () => {
    const { router } = renderApp({ url: '/org/acme', plugins, me: responsible, api: up })
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/dashboard'))
    // Prototype: Início, Âmbito regulatório, Avaliação, Resultados e roadmap, Ativos, Riscos, Integrações, Equipa,
    // Definições. "Organização" holds the scope and settings; the roadmap page does not exist yet.
    // "As minhas tarefas" is analyst-only in the prototype, but a Designated Officer holds task:read and every
    // analyst permission, so no permission can hide it until the grants change (alinha#223).
    expect(await navLabels()).toEqual([
      'Início', 'As minhas tarefas', 'Organização', 'Equipa', 'Avaliação', 'Ativos', 'Riscos', 'Integrações',
    ])
  })

  it('consultant: the client pages of the portfolio', async () => {
    const { router } = renderApp({ url: '/portfolio/acme', plugins, me: consultant, api: up })
    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme/dashboard'))
    // Prototype: Visão geral, Resultados e roadmap, Ativos, Riscos, Evidências automáticas, Histórico.
    expect(await navLabels()).toEqual([
      'Carteira de clientes', 'Painel da carteira', 'Visão geral', 'Rastreabilidade', 'Riscos', 'Integrações', 'Histórico',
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

/**
 * Pages every role of their area may open, so they name no permission. Anything else without a `resource` would
 * show to every role of the area (alinha#209).
 */
const OPEN_TO_EVERY_ROLE = new Set<string>([])

const AREAS: Area[] = ['client', 'consultant', 'portfolio', 'onboarding']

/** Every route that shows a page, with the permission it or a parent route asks for. */
function pages(routes: readonly RouteObject[], inherited?: string, prefix = ''): { path: string; resource?: string }[] {
  return routes.flatMap((route) => {
    const resource = (route.handle as RouteHandle | undefined)?.resource ?? inherited
    const path = [prefix, route.path].filter(Boolean).join('/')
    const own = route.Component || route.element || route.lazy ? [{ path, resource }] : []
    return [...own, ...pages(route.children ?? [], resource, path)]
  })
}

describe('every plugin page and menu entry names the permission that opens it', () => {
  const unguardedRoutes = plugins.flatMap((plugin) =>
    AREAS.flatMap((area) =>
      pages(plugin.routes[area] ?? []).filter((p) => !p.resource).map((p) => `${plugin.id} ${area} ${p.path}`),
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

  it('keeps the allow-list current', () => {
    expect([...OPEN_TO_EVERY_ROLE].filter((r) => !unguardedRoutes.includes(r) && !unguardedNav.includes(r))).toEqual([])
  })
})
