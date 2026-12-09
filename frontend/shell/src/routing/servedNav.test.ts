import { describe, expect, it, vi } from 'vitest'
import type { PluginManifestDto } from '@alinha/api-client'
import type { FrontendPlugin, NavItem } from '@alinha/plugin-sdk'
import { fetchServedPlugins, mergeNav, withServedNav } from './servedNav'

const Icon = () => null
const local: NavItem[] = [
  { label: 'Ativos (local)', path: 'assets', area: 'client', icon: Icon, resource: 'asset', order: 90, shortLabel: 'Ativos' },
  { label: 'Sino', path: 'notifications', area: 'client', icon: Icon, placement: 'header' },
]
const served = [{ label: 'Ativos', path: 'assets', area: 'client' as const, resource: 'asset', action: 'read', order: 60 }]

describe('mergeNav', () => {
  it('takes text, order and permission from the backend and keeps the icon and the mobile label', () => {
    const [entry] = mergeNav(local, served)
    expect(entry).toMatchObject({ label: 'Ativos', order: 60, resource: 'asset', action: 'read', icon: Icon, shortLabel: 'Ativos' })
  })

  it('keeps an entry the backend does not serve, and shows a served one the plugin does not know', () => {
    const merged = mergeNav(local, [...served, { label: 'Novo', path: 'novo', area: 'client', action: 'read', order: 10 }])
    expect(merged.map((n) => n.path)).toEqual(['assets', 'novo', 'notifications'])
    expect(merged.find((n) => n.path === 'novo')?.icon).toBeUndefined()
  })

  it('matches by area as well as path', () => {
    const merged = mergeNav(local, [{ label: 'Ativos', path: 'assets', area: 'consultant', action: 'read', order: 60 }])
    expect(merged).toHaveLength(3)
  })
})

describe('withServedNav', () => {
  const plugin = { id: 'risk-assets', routes: {}, nav: local } as unknown as FrontendPlugin
  const other = { id: 'other', routes: {}, nav: local } as unknown as FrontendPlugin
  const manifest = { id: 'risk-assets', name: 'x', kind: 'FEATURE', version: '1', publishes: [], consumes: [], permissions: [], nav: served } as PluginManifestDto

  it('changes only the plugins the backend lists', () => {
    const [a, b] = withServedNav([plugin, other], [manifest])
    expect(a.nav?.[0].label).toBe('Ativos')
    expect(b).toBe(other)
  })
})

describe('fetchServedPlugins', () => {
  it('reads the list from /api/plugins', async () => {
    const fetchFn = vi.fn().mockResolvedValue(new Response(JSON.stringify([{ id: 'a', nav: [] }]), { headers: { 'Content-Type': 'application/json' } }))
    expect(await fetchServedPlugins(fetchFn)).toEqual([{ id: 'a', nav: [] }])
    expect(fetchFn.mock.calls[0][0]).toBe('/api/plugins')
  })

  it('refuses a response that is not a list of manifests', async () => {
    const fetchFn = vi.fn().mockResolvedValue(new Response(JSON.stringify({ oops: true }), { headers: { 'Content-Type': 'application/json' } }))
    await expect(fetchServedPlugins(fetchFn)).rejects.toThrow('unexpected')
  })
})
