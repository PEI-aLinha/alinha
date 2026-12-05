// The real plugins (plugins.generated.ts, from `pnpm gen:plugins`) mounted in the shell.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import { plugins } from './plugins.generated'
import { ACME, json, meFor, renderApp } from './test-utils'

afterEach(() => vi.unstubAllGlobals())

// The URL changes before the layout renders: wait for the menu, not just the address.
const navLabels = async () =>
  within(await screen.findByRole('navigation', { name: 'Navegação principal' }))
    .getAllByRole('link')
    .map((l) => l.textContent)

describe('the 7 plugins in the shell', () => {
  it('registers every plugin', () => {
    expect(plugins.map((p) => p.id).sort()).toEqual([
      'assessment', 'code-repository', 'dashboard-reports', 'external-surface', 'notifications', 'organization', 'risk-assets',
    ])
  })

  it('mounts the client menu and lands on the dashboard', async () => {
    // Permissions a Designated Officer has (docs/rbac.md), for the entries that name one (alinha#209).
    const me = meFor('responsible', { permissions: ['task:read', 'organization:edit', 'assessment:start', 'asset:read', 'risk:read', 'external-surface:read'] })
    const { router } = renderApp({ url: '/org/acme', plugins, me, api: async () => json({ status: 'UP' }) })
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/dashboard'))
    // Evidence providers (integrations/*) are grouped under the shell's own "Integrações" entry.
    expect(await navLabels()).toEqual([
      'Início', 'As minhas tarefas', 'Organização', 'Avaliação', 'Ativos', 'Riscos', 'Integrações', 'Notificações',
    ])
  })

  it('calls the API with the organization', async () => {
    const notRegistered = { status: 404, code: 'ORGANIZATION_NOT_REGISTERED' }
    // The organization page needs organization:edit (organization plugin, alinha#209).
    const me = meFor('responsible', { permissions: ['organization:edit'] })
    const { calls } = renderApp({ url: '/org/acme/organization', plugins, me, api: async () => json(notRegistered, 404) })
    await waitFor(() => expect(calls.some((c) => c.url.endsWith('/organization/profile'))).toBe(true))
    const profile = calls.find((c) => c.url.endsWith('/organization/profile'))!
    expect(new Headers(profile.init.headers).get('X-Alinha-Tenant')).toBe(ACME.id)
  })

  it('lists the evidence providers on the Integrações page', async () => {
    const me = meFor('responsible', { permissions: ['code-repository:read', 'external-surface:read'] })
    renderApp({ url: '/org/acme/integrations', plugins, me, api: async () => json({ status: 'UP' }) })
    expect(await screen.findByRole('heading', { level: 1, name: 'Integrações' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Repositório de código' })).toHaveAttribute('href', '/org/acme/integrations/code-repository')
    expect(screen.getByRole('link', { name: 'Superfície externa' })).toHaveAttribute('href', '/org/acme/integrations/external-surface')
  })

  it('mounts the consultant menu for a client organization', async () => {
    const me = meFor('consultant', { permissions: ['portfolio:read', 'risk:read', 'external-surface:read'] })
    const { router } = renderApp({ url: '/portfolio/acme', plugins, me, api: async () => json({ status: 'UP' }) })
    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme/dashboard'))
    // external-surface has a consultant page, so the consultant gets the "Integrações" entry too.
    expect(await navLabels()).toEqual(['Carteira de clientes', 'Painel da carteira', 'Visão geral', 'Riscos', 'Integrações'])
  })
})
