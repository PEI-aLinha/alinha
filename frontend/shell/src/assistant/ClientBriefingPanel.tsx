import { useEffect, useId, useState, type ReactNode } from 'react'
import { Link, useLocation } from 'react-router'
import { ArrowUpRight, Building2, ChevronDown, CircleCheck, CircleDashed, MessageSquareText, RefreshCw, TriangleAlert } from 'lucide-react'
import { useHost } from '@alinha/plugin-sdk'
import { Badge, Button, Skeleton, cn, type BadgeTone } from '@alinha/ui'
import { areaBase } from './area'
import {
  briefingHref, briefingSummary, questionAbout, useClientBriefing,
  type BriefingAction, type BriefingSection, type BriefingStatus, type ClientBriefing,
} from './briefing'

const TITLE = 'Contexto do cliente'
const EMPTY = 'Ainda não há informação sobre este cliente.'
const LOAD_FAILED = 'Não foi possível carregar'
/** Tailwind `xl`: the width from which the expanded assistant has room for the column. */
const WIDE_QUERY = '(min-width: 1280px)'

const STATUS: Record<BriefingStatus, { label: string; tone: BadgeTone; Icon: typeof CircleCheck }> = {
  ok: { label: 'Em ordem', tone: 'neutral', Icon: CircleCheck },
  attention: { label: 'Atenção', tone: 'signal', Icon: TriangleAlert },
  none: { label: 'Sem dados', tone: 'outline', Icon: CircleDashed },
}

/** The client the consultant is inside (`/portfolio/:org/...`), or undefined: the briefing is for consultants there only. */
export function useBriefingClient() {
  const { can, organization } = useHost()
  const { pathname } = useLocation()
  const inside = !!organization && areaBase(pathname) === '/portfolio' && pathname.startsWith(`/portfolio/${organization.slug}/`)
  return can('conversation', 'review') && inside ? organization : undefined
}

/** Whether the viewport is wide enough for the column. Without `matchMedia` (old browsers, tests): not wide. */
export function useWideScreen(): boolean {
  const query = typeof window !== 'undefined' && typeof window.matchMedia === 'function' ? window.matchMedia(WIDE_QUERY) : undefined
  const [wide, setWide] = useState(query?.matches ?? false)
  useEffect(() => {
    if (!query) return
    const onChange = (e: MediaQueryListEvent) => setWide(e.matches)
    query.addEventListener('change', onChange)
    return () => query.removeEventListener('change', onChange)
  }, [query])
  return wide
}

function StatusMarker({ status }: { status: BriefingStatus }) {
  const { label, tone, Icon } = STATUS[status]
  return <Badge tone={tone} icon={<Icon className="size-3.5" aria-hidden />}>{label}</Badge>
}

const LINK = 'inline-flex min-h-11 items-center gap-1 rounded-[6px] font-bold text-brand hover:underline focus-visible:outline-2 focus-visible:outline-signal'

function Routed({ href, label, children }: { href: string | undefined; label: string; children: ReactNode }) {
  if (!href) return <>{children}</>
  return (
    <Link to={href} aria-label={label} className={LINK}>
      {children}
      <ArrowUpRight className="size-3.5 flex-none" aria-hidden />
    </Link>
  )
}

function SectionCard({ section, slug, onAsk }: { section: BriefingSection; slug: string; onAsk?: (text: string) => void }) {
  const headingId = useId()
  return (
    <section aria-labelledby={headingId} className="flex flex-col gap-2 rounded-[12px] border border-line bg-paper px-3 py-2.5">
      <div className="flex items-center justify-between gap-2">
        <h4 id={headingId} className="min-w-0 text-[0.8125rem] font-extrabold text-ink">{section.title}</h4>
        <StatusMarker status={section.status} />
      </div>
      {section.items.length > 0 && (
        <dl className="flex flex-col">
          {section.items.map((item) => (
            <div key={item.label} className="flex items-baseline justify-between gap-3 border-t border-line-soft py-1 first:border-t-0">
              <dt className="min-w-0 text-[0.75rem] text-ink-soft">{item.label}</dt>
              <dd className="min-w-0 text-right text-[0.8125rem] font-bold text-ink">
                <Routed href={briefingHref(slug, item.route)} label={`${item.label}: ${item.value}`}>{item.value}</Routed>
              </dd>
            </div>
          ))}
        </dl>
      )}
      {onAsk && (
        <button type="button" onClick={() => onAsk(questionAbout(section))} aria-label={`Perguntar ao assistente sobre ${section.title}`}
          className="inline-flex min-h-11 items-center gap-1.5 self-start rounded-[8px] text-[0.75rem] font-bold text-brand hover:underline focus-visible:outline-2 focus-visible:outline-signal">
          <MessageSquareText className="size-3.5" aria-hidden />
          Perguntar ao assistente
        </button>
      )}
    </section>
  )
}

function NextActions({ actions, slug }: { actions: readonly BriefingAction[]; slug: string }) {
  const headingId = useId()
  if (actions.length === 0) return null
  return (
    <section aria-labelledby={headingId} className="flex flex-col gap-2 rounded-[12px] border-2 border-brand bg-signal-soft/30 px-3 py-2.5">
      <h4 id={headingId} className="text-[0.9375rem] font-extrabold text-brand">O que fazer a seguir</h4>
      <ol className="flex list-decimal flex-col gap-2 pl-5 marker:font-bold marker:text-brand">
        {actions.map((a) => (
          <li key={a.label} className="text-[0.8125rem]">
            <Routed href={briefingHref(slug, a.route)} label={a.label}><strong className="font-extrabold text-ink">{a.label}</strong></Routed>
            <span className="block text-[0.75rem] text-ink-soft">{a.reason}</span>
          </li>
        ))}
      </ol>
    </section>
  )
}

function Body({ briefing, slug, onAsk }: { briefing: ClientBriefing; slug: string; onAsk?: (text: string) => void }) {
  if (briefing.sections.length === 0 && briefing.nextActions.length === 0) {
    return <p className="rounded-[12px] border border-dashed border-line px-3 py-4 text-center text-[0.8125rem] text-ink-soft">{EMPTY}</p>
  }
  return (
    <div className="flex flex-col gap-2.5">
      <NextActions actions={briefing.nextActions} slug={slug} />
      {briefing.sections.map((s) => <SectionCard key={s.id} section={s} slug={slug} onAsk={onAsk} />)}
    </div>
  )
}

const generatedAt = (iso: string) => new Date(iso).toLocaleString('pt-PT', { dateStyle: 'short', timeStyle: 'short' })

interface ContentProps {
  slug: string
  organizationId: string
  organizationName: string
  onAsk?: (text: string) => void
}

/** The briefing's state and body, shared by the strip and the column. */
function useBriefingView({ organizationId, organizationName }: ContentProps) {
  const query = useClientBriefing(organizationId)
  const { data } = query
  const name = data?.organizationName ?? organizationName
  let announcement = ''
  if (query.isPending) announcement = 'A carregar o contexto do cliente…'
  else if (query.isError && !data) announcement = `${LOAD_FAILED} o contexto do cliente.`
  else if (query.isFetching) announcement = 'A atualizar o contexto do cliente…'
  else if (data) announcement = 'Contexto do cliente atualizado.'
  const summary = data ? briefingSummary(data) : query.isPending ? 'A carregar…' : `${LOAD_FAILED}`
  return { query, name, announcement, summary }
}

type View = ReturnType<typeof useBriefingView>

function Content({ view, props }: { view: View; props: ContentProps }) {
  const { query } = view
  const { data } = query
  if (query.isPending) return <div aria-hidden className="flex flex-col gap-2"><Skeleton className="h-16 w-full" /><Skeleton className="h-16 w-full" /></div>
  if (!data) {
    return (
      <div role="alert" className="flex flex-col items-start gap-2 rounded-[12px] border border-line bg-paper-soft px-3 py-2.5">
        <p className="text-[0.8125rem] font-semibold text-ink-soft">{LOAD_FAILED} o contexto deste cliente.</p>
        <Button size="sm" variant="secondary" onClick={() => void query.refetch()}>Tentar de novo</Button>
      </div>
    )
  }
  return (
    <>
      {query.isError && <p role="alert" className="text-[0.75rem] font-semibold text-danger">Não foi possível atualizar. Está a ver a informação anterior.</p>}
      <Body briefing={data} slug={props.slug} onAsk={props.onAsk} />
    </>
  )
}

function Footer({ view }: { view: View }) {
  const { query } = view
  return (
    <div className="flex items-center justify-between gap-2 text-[0.75rem] text-muted">
      <span>{query.data ? `Atualizado em ${generatedAt(query.data.generatedAt)}` : ''}</span>
      <button type="button" onClick={() => void query.refetch()} disabled={query.isFetching} aria-label="Atualizar o contexto do cliente"
        className="flex size-11 flex-none items-center justify-center rounded-[10px] text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal disabled:opacity-60">
        <RefreshCw className={cn('size-4', query.isFetching && 'animate-spin motion-reduce:animate-none')} aria-hidden />
      </button>
    </div>
  )
}

function Strip({ props }: { props: ContentProps }) {
  const [open, setOpen] = useState(false)
  const view = useBriefingView(props)
  const panelId = useId()
  return (
    <div className="border-b border-brand-soft bg-paper">
      <button type="button" aria-expanded={open} aria-controls={panelId} onClick={() => setOpen((v) => !v)}
        className="flex min-h-11 w-full items-center gap-2 px-4 text-left text-[0.8125rem] font-bold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-signal">
        <Building2 className="size-4 flex-none" aria-hidden />
        <span className="min-w-0 truncate">{TITLE}: {view.name}</span>
        <span className="ml-auto flex-none text-[0.75rem] font-semibold text-ink-soft">{view.summary}</span>
        <ChevronDown className={cn('size-4 flex-none transition-transform motion-reduce:transition-none', open && 'rotate-180')} aria-hidden />
      </button>
      <p role="status" aria-live="polite" className="sr-only">{view.announcement}</p>
      {open && (
        <div id={panelId} className="flex max-h-[min(360px,45vh)] flex-col gap-2 overflow-y-auto px-4 pb-2">
          <Content view={view} props={props} />
          <Footer view={view} />
        </div>
      )}
    </div>
  )
}

function Column({ props }: { props: ContentProps }) {
  const view = useBriefingView(props)
  return (
    <aside aria-label={TITLE} className="flex w-[300px] flex-none flex-col gap-2.5 overflow-y-auto border-l border-brand-soft bg-paper px-3.5 py-4">
      <div className="flex items-center gap-2">
        <Building2 className="size-4 flex-none text-brand" aria-hidden />
        <div className="flex min-w-0 flex-col">
          <span className="text-[0.75rem] font-bold text-muted">{TITLE}</span>
          <h3 className="truncate text-[0.9375rem] font-extrabold text-brand">{view.name}</h3>
        </div>
      </div>
      <p role="status" aria-live="polite" className="sr-only">{view.announcement}</p>
      <Content view={view} props={props} />
      <Footer view={view} />
    </aside>
  )
}

export interface ClientBriefingPanelProps {
  /** `strip`: collapsible, at the top of the chat. `column`: always open, beside it (wide screens). */
  variant: 'strip' | 'column'
  /** Puts a question in the composer (never sends it). Leave out when there is no composer to fill. */
  onAsk?: (text: string) => void
}

/** The consultant's briefing of the client they are in. Draws nothing for anyone else, or outside a client. */
export function ClientBriefingPanel({ variant, onAsk }: ClientBriefingPanelProps) {
  const organization = useBriefingClient()
  if (!organization) return null
  const props: ContentProps = { slug: organization.slug, organizationId: organization.id, organizationName: organization.name, onAsk }
  return variant === 'strip' ? <Strip props={props} /> : <Column props={props} />
}
