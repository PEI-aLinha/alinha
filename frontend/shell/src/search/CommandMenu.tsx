import { useCallback, useContext, useEffect, useMemo, useState } from 'react'
import { useLocation, useNavigate } from 'react-router'
import { FileText } from 'lucide-react'
import { PluginHostContext, type FrontendPlugin, type SearchEntry } from '@alinha/plugin-sdk'
import { CommandPalette, type PaletteEntry } from '@alinha/ui'
import type { FrameSection } from '../layouts/frameLinks'
import { MOD_KEY } from './useCommandMenu'

interface Entry extends PaletteEntry { to: string }

/** `/org/acme/risks` → `/org/acme`; null outside an organization's pages (e.g. the consultant's portfolio). */
export function organizationBase(pathname: string): string | null {
  return pathname.match(/^\/(?:org|portfolio)\/[^/]+/)?.[0] ?? null
}

/** Joins an organization's base path and the path a plugin gave (relative to it, query allowed). */
export const entryPath = (base: string, to: string) => `${base}/${to.replace(/^\//, '')}`

/** Runs one plugin's search hook (inside the host) and hands the result up. Rendered only while the search is open. */
function PluginEntries({ plugin, onEntries }: { plugin: FrontendPlugin; onEntries: (id: string, entries: SearchEntry[]) => void }) {
  const entries = plugin.useSearchEntries?.() ?? []
  // A hook returns a new array on every render: hand it up only when its content changed, or this would loop.
  const signature = JSON.stringify(entries)
  useEffect(() => { onEntries(plugin.id, entries) }, [plugin.id, signature, onEntries])
  return null
}

/**
 * Search (⌘K): the menu's pages, and what the plugins offer for the organization on screen (assets, risks, questions...).
 * A plugin's hook only runs while the dialog is open, so nothing is loaded for a search nobody opens.
 */
export function CommandMenu({ open, onOpenChange, sections, plugins }: {
  open: boolean
  onOpenChange: (open: boolean) => void
  sections: readonly FrameSection[]
  plugins: readonly FrontendPlugin[]
}) {
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const host = useContext(PluginHostContext)
  const base = organizationBase(pathname)
  const [contributed, setContributed] = useState<Record<string, SearchEntry[]>>({})
  const collect = useCallback((id: string, entries: SearchEntry[]) => setContributed((c) => (c[id] === entries ? c : { ...c, [id]: entries })), [])

  const entries = useMemo<Entry[]>(() => {
    const pages = sections.flatMap((s) => s.links).map((l) => ({
      id: `page-${l.to}`, label: l.label, group: 'Ir para', to: l.to,
      icon: l.icon ? <l.icon className="size-4" /> : <FileText className="size-4" aria-hidden />,
    }))
    const content = !base ? [] : Object.entries(contributed).flatMap(([plugin, list]) => list.map((e) => ({
      id: `${plugin}-${e.id}`, label: e.label, hint: e.hint, group: e.group, to: entryPath(base, e.to), content: true,
    })))
    return [...pages, ...content]
  }, [sections, contributed, base])

  const sources = open && base && host ? plugins.filter((p) => p.useSearchEntries) : []
  return (
    <>
      {sources.map((p) => <PluginEntries key={p.id} plugin={p} onEntries={collect} />)}
      <CommandPalette
        open={open}
        onOpenChange={onOpenChange}
        entries={entries}
        modifier={MOD_KEY}
        placeholder="Procurar páginas, ativos, riscos…"
        onSelect={(e) => void navigate(e.to)}
      />
    </>
  )
}
