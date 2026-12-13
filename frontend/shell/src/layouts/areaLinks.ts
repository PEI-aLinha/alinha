import { Plug, Sparkles } from 'lucide-react'
import type { FrontendPlugin, NavArea, NavItem } from '@alinha/plugin-sdk'
import { ASSISTANT_PATH, headerNav, INTEGRATIONS_PATH, integrationNav, pluginNav } from '../routing/plugins'
import type { Can } from '../session/permissions'
import type { FrameLink } from './frameLinks'

/** Menu positions of the shell's own entries (plugins use `order` on the same scale). */
const INTEGRATIONS_ORDER = 70
/** Always the first entry, before whatever the plugins put (they start at 10), on the side menu and on the tab bar. */
const ASSISTANT_ORDER = -1

const DEFAULT_ORDER = 100

type MenuEntry = Pick<NavItem, 'label' | 'path' | 'icon' | 'order' | 'shortLabel' | 'mobileOrder'> & Pick<FrameLink, 'emphasis'>

/**
 * Side menu of an organization area, under `base` (e.g. /org/acme): the plugins' entries, one "Integrações" entry
 * when the user can see at least one evidence provider, and "Assistente" for whoever may read conversations.
 * `assistant: false` leaves «Assistente» out: inside a client, the portfolio one gives way to the client's own.
 */
export function areaLinks(
  plugins: readonly FrontendPlugin[], area: NavArea, can: Can, base: string,
  { assistant: withAssistant = true }: { assistant?: boolean } = {},
): FrameLink[] {
  const hub: MenuEntry = { label: 'Integrações', path: INTEGRATIONS_PATH, icon: Plug, order: INTEGRATIONS_ORDER }
    const assistant: MenuEntry = { label: 'Assistente', path: ASSISTANT_PATH, icon: Sparkles, order: ASSISTANT_ORDER, mobileOrder: ASSISTANT_ORDER, emphasis: 'assistant' }
  const entries: MenuEntry[] = [
    ...pluginNav(plugins, area, can),
    ...(integrationNav(plugins, area, can).length > 0 ? [hub] : []),
    // In the portfolio it is the read-only one across all clients (ADR 0028): `portfolio:read`, not a conversation of one.
    ...(withAssistant && (area === 'portfolio' ? can('portfolio', 'read') : can('conversation', 'read')) ? [assistant] : []),
  ].sort((a, b) => (a.order ?? DEFAULT_ORDER) - (b.order ?? DEFAULT_ORDER)) // stable: equal positions keep their order
  return entries.map((n) => ({ to: `${base}/${n.path}`, label: n.label, icon: n.icon, shortLabel: n.shortLabel, mobileOrder: n.mobileOrder, emphasis: n.emphasis }))
}

/** Header buttons of an area under `base` (e.g. the notifications bell at /org/acme/notifications). */
export function headerLinks(plugins: readonly FrontendPlugin[], area: NavArea, can: Can, base: string): FrameLink[] {
  return headerNav(plugins, area, can).map((n) => ({ to: `${base}/${n.path}`, label: n.label, icon: n.icon, useBadge: n.useBadge }))
}
