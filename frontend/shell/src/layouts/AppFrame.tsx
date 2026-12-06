import { Suspense, type ReactNode } from 'react'
import { Link, useLocation } from 'react-router'
import { LogOut, Search } from 'lucide-react'
import { Avatar, Kbd, Logo, cn, initialsOf } from '@alinha/ui'
import { AppearanceMenu } from '../appearance/AppearanceMenu'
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
export function AppFrame({ sections, subtitle, actions = [], tools, children }: AppFrameProps) {
  const { me } = useSession()
  const { pathname } = useLocation()
  const initials = initialsOf(me.user.name)
  // The organization (or client) whose pages are open: the last section's heading.
  const scope = sections.map((s) => s.heading).filter(Boolean).at(-1)
  const search = useCommandMenu()

  return (
    <div className="min-h-dvh bg-paper md:flex">
      <RouteAnnouncer scope={scope} />
      <a href="#conteudo" className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-[100] focus:rounded-[10px] focus:bg-brand focus:px-4 focus:py-2 focus:text-white">
        Saltar para o conteúdo
      </a>

      <aside aria-label="Barra lateral" className="sticky top-0 hidden h-dvh w-[232px] shrink-0 flex-col border-r border-line-soft bg-paper-soft px-5 pb-7 pt-8 md:flex">
        <div className="flex items-center justify-between pl-1">
          <Link to="/" aria-label="aLinha, página inicial" className="rounded-[8px] focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-brand">
            <Logo />
          </Link>
          <div className="flex items-center gap-0.5">
            {actions.map((link) => <HeaderLink key={link.to} link={link} active={isLinkActive(link, pathname)} />)}
            <HelpMenu />
            <AppearanceMenu />
          </div>
        </div>
        {tools && <div className="mt-6">{tools}</div>}
        <button
          type="button"
          onClick={() => search.setOpen(true)}
          className="mt-6 flex h-10 items-center gap-2.5 rounded-[10px] border border-line-soft bg-paper px-3 text-[0.9375rem] font-semibold text-ink-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand"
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
            <p className="truncate text-[0.8125rem] font-bold">{me.user.name}</p>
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
          {actions.map((link) => <HeaderLink key={link.to} link={link} active={isLinkActive(link, pathname)} />)}
          <HelpMenu compact />
          <AppearanceMenu account={{ initials, name: me.user.name, subtitle }} onSignOut={() => signOut(plugins)} />
        </div>
      </header>

      <main id="conteudo" tabIndex={-1} className="min-w-0 flex-1 px-14 pb-16 pt-11 outline-none max-lg:px-8 max-md:px-5 max-md:pb-28 max-md:pt-6">
        <div className="mx-auto flex max-w-[1152px] flex-col gap-7">
          <Suspense fallback={<LoadingPage />}>{children}</Suspense>
        </div>
      </main>

      <MobileTabBar links={sections.flatMap((s) => s.links)} />
      <CommandMenu open={search.open} onOpenChange={search.setOpen} sections={sections} plugins={plugins} />
    </div>
  )
}

/** An icon button of the header: `label` names it for screen readers and shows as its tooltip. */
function HeaderLink({ link, active }: { link: FrameLink; active: boolean }) {
  const Icon = link.icon
  return (
    <Link
      to={link.to}
      aria-label={link.label}
      title={link.label}
      aria-current={active ? 'page' : undefined}
      className={cn(
        'grid size-10 place-items-center rounded-full transition-colors duration-150',
        'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand',
        active ? 'bg-brand-soft text-brand' : 'text-ink-soft hover:bg-paper-deep/60 hover:text-ink',
      )}
    >
      {Icon ? <Icon className="size-5" aria-hidden /> : <span className="text-[0.75rem] font-bold">{link.label.slice(0, 1)}</span>}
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
        active ? 'bg-brand-soft font-bold text-brand' : 'font-semibold text-ink-soft hover:bg-paper-deep/60 hover:text-ink',
      )}
    >
      {Icon && <Icon className="size-[18px] shrink-0" aria-hidden />}
      <span className="truncate">{link.label}</span>
    </Link>
  )
}
