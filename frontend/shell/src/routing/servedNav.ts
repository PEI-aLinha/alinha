import { useQuery } from '@tanstack/react-query'
import type { PluginManifestDto } from '@alinha/api-client'
import type { FrontendPlugin, NavItem } from '@alinha/plugin-sdk'
import { API_REQUEST, readJson } from '../http'

const isManifest = (v: unknown): v is PluginManifestDto => {
  const m = v as PluginManifestDto | null
  return !!m && typeof m.id === 'string' && Array.isArray(m.nav)
}

/** GET /api/plugins: the plugins' manifests, each with the menu entries the caller may see. */
export async function fetchServedPlugins(fetchFn: typeof fetch = fetch): Promise<PluginManifestDto[]> {
  const res = await fetchFn('/api/plugins', { ...API_REQUEST, headers: { Accept: 'application/json' } })
  const body = await readJson<unknown>(res, '/plugins')
  if (!Array.isArray(body) || !body.every(isManifest)) throw new Error('/api/plugins returned an unexpected response')
  return body
}

const sameEntry = (a: { area: string; path: string }, b: { area: string; path: string }) => a.area === b.area && a.path === b.path

/**
 * The plugin's menu: the entries the backend serves (text, order and permission come from there, so they are
 * declared once), joined by area and path with what only the frontend has (icon, mobile label, header badge).
 * An entry the backend does not serve keeps working from the plugin's own `nav` until the plugin drops it.
 */
export function mergeNav(local: readonly NavItem[], served: PluginManifestDto['nav']): NavItem[] {
  // The onboarding area has no menu; the backend never sends it, and `NavArea` does not have it.
  const entries = served.flatMap((e) => (e.area === 'onboarding' ? [] : [{ ...e, area: e.area }]))
  const fromBackend = entries.map((e): NavItem => {
    const own = local.find((n) => sameEntry(n, e))
    return { ...own, label: e.label, path: e.path, area: e.area, resource: e.resource, action: e.action, order: e.order }
  })
  return [...fromBackend, ...local.filter((n) => !served.some((e) => sameEntry(n, e)))]
}

/** The plugins with their menu from `/api/plugins`. A plugin the backend does not list keeps its own `nav`. */
export function withServedNav(plugins: readonly FrontendPlugin[], served: readonly PluginManifestDto[]): FrontendPlugin[] {
  return plugins.map((p) => {
    const manifest = served.find((m) => m.id === p.id)
    return manifest ? { ...p, nav: mergeNav(p.nav ?? [], manifest.nav) } : p
  })
}

/**
 * The plugins with the menu the backend serves. While it loads, or if it cannot be read, the plugins' own `nav`
 * is used, so the menu never goes missing because of this call.
 */
export function useServedPlugins(plugins: readonly FrontendPlugin[]): readonly FrontendPlugin[] {
  const { data } = useQuery({ queryKey: ['plugins', 'served'], queryFn: () => fetchServedPlugins(), retry: false, staleTime: Infinity })
  return data ? withServedNav(plugins, data) : plugins
}
