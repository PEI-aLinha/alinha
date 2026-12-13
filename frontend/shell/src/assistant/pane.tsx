import { createContext, useContext, useEffect, useMemo, useRef, useState, type MouseEvent } from 'react'
import { Link, matchRoutes, renderMatches, useLocation, useSearchParams, type RouteObject } from 'react-router'
import { ArrowUpRight, X } from 'lucide-react'
import { PANE_COMPACT_BELOW, PaneModeContext, PaneWidthContext } from '@alinha/ui'
import type { FrontendPlugin, NavArea } from '@alinha/plugin-sdk'
import { INTEGRATIONS_PATH, pluginRoutes } from '../routing/plugins'
import { IntegrationsPage } from '../pages/IntegrationsPage'

/** `?ver=<page>` on the assistant's page: the page the assistant pointed to, open beside the chat. */
export const PANE_PARAM = 'ver'

/** A page of the area (`assets`, `assessment/<id>`): lower case, digits and hyphens between slashes, never an address outside the area. */
const PAGE = /^[a-z0-9-]+(\/[a-z0-9-]+)*$/

export function validPaneRoute(route: string | null): string | null {
  return route && PAGE.test(route) ? route : null
}

/** Opens a page of the area beside the chat; provided by the assistant's page and by the floating chat. */
export const OpenBesideContext = createContext<((route: string) => void) | null>(null)

/** The way to show a page beside the chat, if where the card is shown has one. */
export const useOpenBeside = () => useContext(OpenBesideContext)

const AREA_PATTERN: Record<NavArea, string> = { client: 'org/:org', consultant: 'portfolio/:org', portfolio: 'portfolio' } as Record<NavArea, string>

/** The width of the element, kept up to date while the panel is resized (0 where ResizeObserver does not exist). */
function useElementWidth<T extends HTMLElement>() {
  const ref = useRef<T>(null)
  const [width, setWidth] = useState(0)
  useEffect(() => {
    const el = ref.current
    if (!el || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(([entry]) => setWidth(Math.round(entry?.contentRect.width ?? 0)))
    observer.observe(el)
    return () => observer.disconnect()
  }, [])
  return [ref, width] as const
}

/**
 * A page of the area shown beside the chat, without leaving the conversation (the way Tally and Vanta show what the
 * assistant talks about). It renders the plugin's own route with the host the area already provides, so it is the
 * same page, with the same permissions; a link inside it opens in the panel, not in the whole window. A page the
 * person may not see, or that does not exist, says so inside the panel.
 */
export function PagePane({ route, base, area, plugins, onNavigate, onClose }: {
  route: string
  /** `/org/acme` or `/portfolio/acme`. */
  base: string
  area: NavArea
  plugins: readonly FrontendPlugin[]
  onNavigate: (route: string) => void
  onClose: () => void
}) {
  const routes = useMemo<RouteObject[]>(() => [{
    path: AREA_PATTERN[area],
    children: [{ path: INTEGRATIONS_PATH, element: <IntegrationsPage plugins={plugins} area={area} /> }, ...pluginRoutes(plugins, area)],
  }], [plugins, area])
  const matches = useMemo(() => matchRoutes(routes, `${base}/${route}`), [routes, base, route])
  const title = (matches?.at(-1)?.route.handle as { title?: string } | undefined)?.title ?? 'Página'
  const here = `${base}/${route}`
  const [bodyRef, width] = useElementWidth<HTMLDivElement>()

  // A link in the panel keeps the person in the chat: it changes the panel's page, never the window's.
  const intercept = (event: MouseEvent) => {
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
    const anchor = (event.target as HTMLElement).closest('a[href]')
    if (!anchor || anchor.getAttribute('target') === '_blank') return
    const url = new URL(anchor.getAttribute('href') ?? '', `${window.location.origin}${here}/`)
    if (url.origin !== window.location.origin || !url.pathname.startsWith(`${base}/`)) return
    const next = validPaneRoute(url.pathname.slice(base.length + 1).replace(/\/+$/, ''))
    if (!next) return
    event.preventDefault()
    event.stopPropagation()
    onNavigate(next)
  }

  return (
    <aside aria-label={`Ao lado do chat: ${title}`} className="flex min-h-0 min-w-0 flex-1 animate-slide-in flex-col border-l border-line-soft bg-paper max-lg:absolute max-lg:inset-0 max-lg:z-10">
      <header className="flex items-center gap-2 border-b border-line-soft py-2 pl-4 pr-2">
        <h2 className="min-w-0 flex-1 truncate text-[0.9375rem] font-extrabold">{title}</h2>
        <Link to={here} aria-label="Abrir em página inteira" title="Abrir em página inteira"
          className="grid size-9 place-items-center rounded-[10px] text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-brand">
          <ArrowUpRight className="size-[18px]" aria-hidden />
        </Link>
        <button type="button" onClick={onClose} aria-label="Fechar o painel" title="Fechar o painel"
          className="grid size-9 place-items-center rounded-[10px] text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-brand">
          <X className="size-[18px]" aria-hidden />
        </button>
      </header>
      {/* data-pane: compact, reflowing content (see index.css); the page's own header is left out (PaneModeContext). */}
      <div ref={bodyRef} data-pane data-pane-compact={width > 0 && width < PANE_COMPACT_BELOW ? '' : undefined} className="min-h-0 min-w-0 flex-1 scroll-smooth overflow-y-auto overflow-x-hidden overscroll-contain p-4 max-sm:p-3" onClickCapture={intercept}>
        <PaneModeContext.Provider value>
          <PaneWidthContext.Provider value={width}>
            {matches ? renderMatches(matches) : <p className="text-sm text-ink-soft">Esta página não está disponível ao lado do chat.</p>}
          </PaneWidthContext.Provider>
        </PaneModeContext.Provider>
      </div>
    </aside>
  )
}

/** The page open beside the chat, from the address, and how to change it. */
export function usePaneParam() {
  const [params, setParams] = useSearchParams()
  const { search } = useLocation()
  const route = validPaneRoute(params.get(PANE_PARAM))
  const set = (next: string | null) => setParams((current) => {
    const copy = new URLSearchParams(current)
    if (next) copy.set(PANE_PARAM, next)
    else copy.delete(PANE_PARAM)
    return copy
  }, { replace: true })
  return { route, set, search }
}
