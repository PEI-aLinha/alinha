import { Suspense, useEffect, useState, type ReactNode } from 'react'
import { Link, matchPath, useLocation } from 'react-router'
import { LogOut, MessageCircle, Search, Sparkles } from 'lucide-react'
import { useHost, type HeaderBadge } from '@alinha/plugin-sdk'
import { Avatar, Kbd, Logo, cn, initialsOf } from '@alinha/ui'
import { AppearanceMenu } from '../appearance/AppearanceMenu'
import { ChatWidget } from '../assistant/ChatWidget'
import { ASSISTANT_PATH } from '../routing/plugins'
import { LoadingPage } from '../pages/StatusPages'
import { useSession } from '../session/SessionGate'
import { isLinkActive, type FrameLink, type FrameSection } from './frameLinks'
import { MobileTabBar } from './MobileTabBar'
import { RouteAnnouncer } from './RouteAnnouncer'
import { plugins } from '../plugins.generated'
import { signOut } from '../session/signOut'
import { CommandMenu } from '../search/CommandMenu'
import { HelpMenu } from '../search/HelpMenu'
import { MOD_KEY, useCommandMenu } from '../search/useCommandMenu'

export type { FrameLink, FrameSection } from './frameLinks'

interface AppFrameProps {
  sections: FrameSection[]
  /** Under the person's name: their organization or their role. */
  subtitle: string
  /** Icon buttons at the top of every page (the plugins' header entries, e.g. the notifications bell). */
  actions?: FrameLink[]
  /** Extra controls under the logo (e.g. the consultant's client switcher). Desktop only: on mobile the tab bar reaches the same places. */
  tools?: ReactNode
  children: ReactNode
}

/**
 * Side navigation (232 px) and centred content on desktop; top bar and tab bar on mobile.
 * Layout and spacing from the MS3 prototype (frontend-prototype/src/app/AppShell.tsx).
 */
export function AppFrame({ actions = [], ...props }: AppFrameProps) {
  return <WithBadges links={actions}>{(badges) => <FrameLayout {...props} actions={actions} badges={badges} />}</WithBadges>
}

const NO_BADGE: HeaderBadge = {}

const ASSISTANT_ROUTES = ['/org', '/portfolio'].map((area) => `${area}/:org/${ASSISTANT_PATH}/*`)

/**
 * Reads each header button's badge once per page and hands the values to `children`: the header is drawn twice
 * (desktop side bar, mobile top bar), and both copies show the same values (`NavItem.useBadge` contract).
 */
function WithBadges({ links, children }: { links: readonly FrameLink[]; children: (badges: readonly HeaderBadge[]) => ReactNode }) {
  if (links.length === 0) return <>{children([])}</>
  const [first, ...rest] = links
  const withRest = (badge: HeaderBadge) => <WithBadges links={rest}>{(others) => children([badge, ...others])}</WithBadges>
  return first.useBadge ? <ReadBadge key={first.to} useBadge={first.useBadge}>{withRest}</ReadBadge> : withRest(NO_BADGE)
}

/** Its own component, keyed by the button, so a plugin's hook never inherits another button's hook state. */
function ReadBadge({ useBadge, children }: { useBadge: () => HeaderBadge; children: (badge: HeaderBadge) => ReactNode }) {
  return <>{children(useBadge())}</>
}

function FrameLayout({ sections, subtitle, actions, badges, tools, children }: Omit<AppFrameProps, 'actions'> & {
  actions: FrameLink[]
  badges: readonly HeaderBadge[]
}) {
  const { me } = useSession()
  const { pathname } = useLocation()
  const initials = initialsOf(me.user.name)
  // The organization (or client) whose pages are open: the last section's heading.
  const scope = sections.map((s) => s.heading).filter(Boolean).at(-1)
  const search = useCommandMenu()
  const { organization, can } = useHost()
  // The AI assistant is the core's (ADR 0016): on every page of one organization, for whoever may read conversations.
  // Not on the portfolio (no organization to ask about) and never in the onboarding (it has its own layout).
  const hasAssistant = organization !== null && can('conversation', 'read')
  const [chatOpen, setChatOpen] = useState(false)
  const toggleChat = () => setChatOpen((v) => !v)
  // «Assistente» is the chat itself: it takes the whole window, and there is no floating one beside it.
  const onAssistantPage = hasAssistant && ASSISTANT_ROUTES.some((path) => matchPath(path, pathname) !== null)
  const hasWidget = hasAssistant && !onAssistantPage
  useEffect(() => {
    if (onAssistantPage) setChatOpen(false)
  }, [onAssistantPage])
  const headerLinks = (
    <>
      {actions.map((link, i) => (
        <HeaderButton key={link.to} link={link} badge={badges[i] ?? NO_BADGE} active={isLinkActive(link, pathname)} />
      ))}
    </>
  )

  return (
    <div className={cn('bg-paper md:flex', onAssistantPage ? 'flex h-dvh flex-col overflow-hidden md:flex-row' : 'min-h-dvh')}>
      <RouteAnnouncer scope={scope} />
      {/* Says a new count out loud once, whichever copy of the header is on screen (the badges are aria-hidden). */}
      <p role="status" aria-live="polite" className="sr-only">
        {actions.flatMap((link, i) => (shownCount(badges[i] ?? NO_BADGE) > 0 ? [countLabel(link, badges[i])] : [])).join('. ')}
      </p>
      <a href="#conteudo" className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-[100] focus:rounded-[10px] focus:bg-brand focus:px-4 focus:py-2 focus:text-white">
        Saltar para o conteúdo
      </a>

      <aside aria-label="Barra lateral" className="sticky top-0 hidden h-dvh w-[232px] shrink-0 flex-col border-r border-line-soft bg-paper-soft px-5 pb-7 pt-8 md:flex">
        <div className="flex items-center justify-between pl-1">
          <Link to="/" aria-label="aLinha, página inicial" className="rounded-[8px] focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-brand">
            <Logo />
          </Link>
          <div className="flex items-center gap-0.5">
            {headerLinks}
            <HelpMenu />
            <AppearanceMenu />
          </div>
        </div>
        {tools && <div className="mt-6">{tools}</div>}
        <button
          type="button"
          onClick={() => search.setOpen(true)}
          className={cn('mt-6 flex h-10 items-center gap-2.5 rounded-[10px] border border-line-soft bg-paper px-3 text-[0.9375rem] font-semibold text-ink-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand')}
        >
          <Search className="size-4" aria-hidden />
          <span className="flex-1 text-left">Procurar</span>
          <Kbd>{MOD_KEY}</Kbd><Kbd>K</Kbd>
        </button>
        <nav aria-label="Navegação principal" className="mt-9 flex flex-1 flex-col gap-5 overflow-y-auto">
          {sections.map((section, i) => (
            <div key={section.heading ?? i} className="flex flex-col gap-1">
              {section.heading && <p className="eyebrow mb-1 truncate px-3 text-[0.75rem] text-muted">{section.heading}</p>}
              <ul className="flex flex-col gap-1">
                {section.links.map((link) => <li key={link.to}><SideLink link={link} active={isLinkActive(link, pathname)} /></li>)}
              </ul>
            </div>
          ))}
        </nav>
        <div className="flex items-center gap-2.5 border-t border-line-soft pt-4">
          <Avatar initials={initials} size={36} />
          <div className="min-w-0 flex-1">
            <p className="truncate text-sm font-bold">{me.user.name}</p>
            <p className="truncate text-[0.75rem] text-muted">{subtitle}</p>
          </div>
          <button type="button" onClick={() => signOut(plugins)} aria-label="Terminar sessão" title="Terminar sessão"
            className="grid size-11 shrink-0 place-items-center rounded-[10px] text-ink-soft hover:bg-paper hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand">
            <LogOut className="size-4" aria-hidden />
          </button>
        </div>
      </aside>

      <header className="sticky top-0 z-30 flex h-14 items-center justify-between border-b border-line-soft bg-paper/95 px-5 backdrop-blur md:hidden">
        <Link to="/" aria-label="aLinha, página inicial"><Logo className="h-7" /></Link>
        <div className="flex items-center gap-1">
          <button type="button" aria-label="Procurar" onClick={() => search.setOpen(true)} className="grid size-11 place-items-center rounded-full text-ink-soft hover:text-ink">
            <Search className="size-5" aria-hidden />
          </button>
          {hasWidget && <AssistantButton open={chatOpen} onToggle={toggleChat} />}
          {headerLinks}
          <HelpMenu compact />
          <AppearanceMenu account={{ initials, name: me.user.name, subtitle }} onSignOut={() => signOut(plugins)} />
        </div>
      </header>

      {/* Filling, only the page's own lists scroll; on mobile it stops above the fixed tab bar. */}
      <main id="conteudo" tabIndex={-1} className={cn('min-w-0 flex-1 outline-none', onAssistantPage
        ? 'flex min-h-0 flex-col max-md:pb-[calc(3.8125rem+max(env(safe-area-inset-bottom),6px))]'
        : 'px-14 pb-16 pt-11 max-lg:px-8 max-md:px-5 max-md:pb-28 max-md:pt-6')}>
        <div className={onAssistantPage ? 'flex min-h-0 flex-1 flex-col' : 'mx-auto flex max-w-[1152px] flex-col gap-7'}>
          <Suspense fallback={<LoadingPage />}>{children}</Suspense>
        </div>
      </main>

      <MobileTabBar links={sections.flatMap((s) => s.links)} />
      {/* Desktop has no button in the side bar: this one, under the panel's corner, opens it from any page. */}
      {hasWidget && <AssistantButton floating open={chatOpen} onToggle={toggleChat} />}
      {hasWidget && <ChatWidget open={chatOpen} onOpenChange={setChatOpen} />}
      <CommandMenu open={search.open} onOpenChange={search.setOpen} sections={sections} plugins={plugins} />
    </div>
  )
}

/** Most a header badge shows; above it, "99+". */
const MAX_BADGE = 99

/** Only a known count above zero is shown; while loading, at 0 or after a failure there is no number. */
function shownCount({ count, isError }: HeaderBadge): number {
  return !isError && count && count > 0 ? count : 0
}

/** The button's accessible name and tooltip: its label, with the count or that it is unavailable. */
function countLabel(link: FrameLink, badge: HeaderBadge): string {
  if (badge.isError) return `${link.label} (número por ler indisponível)`
  const count = shownCount(badge)
  return count > 0 ? `${link.label}: ${count} por ler` : link.label
}

const ASSISTANT_LABEL = 'Assistente IA'

/**
 * Opens and closes the AI assistant's chat (#350). The panel itself is [ChatWidget]. Round and filled with the brand
 * colour: in the mobile top bar, and on desktop (`floating`) in the bottom right corner.
 */
function AssistantButton({ open, onToggle, floating = false }: { open: boolean; onToggle: () => void; floating?: boolean }) {
  const Icon = floating ? MessageCircle : Sparkles
  return (
    <button
      type="button"
      onClick={onToggle}
      aria-label={ASSISTANT_LABEL}
      title={ASSISTANT_LABEL}
      aria-expanded={open}
      className={cn(
        'grid place-items-center rounded-full bg-brand text-white transition-opacity duration-150 hover:opacity-90',
        'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand',
        floating ? 'fixed bottom-6 right-6 z-[80] size-12 shadow-[0_8px_24px_rgb(var(--shadow-rgb)/0.22)] max-md:hidden' : 'size-10',
      )}
    >
      <Icon className="size-5 shrink-0" aria-hidden />
    </button>
  )
}

/**
 * An icon button of the header: `label` names it for screen readers and shows as its tooltip. With a count
 * (`useBadge`, e.g. unread notifications) it also shows the count and says it ("Notificações: 3 por ler").
 */
function HeaderButton({ link, active, badge }: { link: FrameLink; active: boolean; badge: HeaderBadge }) {
  const Icon = link.icon
  const count = shownCount(badge)
  const name = countLabel(link, badge)
  return (
    <Link
      to={link.to}
      aria-label={name}
      title={name}
      aria-current={active ? 'page' : undefined}
      className={cn(
        'relative grid size-10 place-items-center rounded-full transition-colors duration-150',
        'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand',
        active ? 'bg-brand-soft text-brand' : 'text-ink-soft hover:bg-paper-deep/60 hover:text-ink',
      )}
    >
      {Icon ? <Icon className="size-5" aria-hidden /> : <span className="text-[0.75rem] font-bold">{link.label.slice(0, 1)}</span>}
      {count > 0 && (
        <span
          aria-hidden
          data-testid="header-badge"
          className="absolute right-0.5 top-0.5 min-w-[18px] rounded-full bg-brand px-1 text-center text-[0.6563rem] font-extrabold leading-[18px] text-white ring-2 ring-paper"
        >
          {count > MAX_BADGE ? `${MAX_BADGE}+` : count}
        </span>
      )}
    </Link>
  )
}

function SideLink({ link, active }: { link: FrameLink; active: boolean }) {
  const Icon = link.icon
  return (
    <Link
      to={link.to}
      aria-current={active ? 'page' : undefined}
      className={cn(
        'flex h-10 items-center gap-2.5 rounded-[10px] px-3 text-[0.9375rem] transition-colors duration-150',
        'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand',
        link.emphasis === 'assistant'
          ? 'nav-glow font-bold text-brand'
          : active ? 'bg-brand-soft font-bold text-brand' : 'font-semibold text-ink-soft hover:bg-paper-deep/60 hover:text-ink',
      )}
      data-emphasis={link.emphasis}
    >
      {Icon && <Icon className="size-[18px] shrink-0" aria-hidden />}
      <span className="truncate">{link.label}</span>
    </Link>
  )
}
