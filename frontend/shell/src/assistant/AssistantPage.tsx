import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router'
import { History, SquarePen } from 'lucide-react'
import { useToast } from '@alinha/ui'
import { ASSISTANT_PATH } from '../routing/plugins'
import { areaBase } from './area'
import { BriefingLayout, askAboutFor } from './BriefingLayout'
import { ChatThread } from './ChatThread'
import { HistoryMenu } from './ConversationNav'
import { ConversationsError, ConversationsLoading, GONE, useAssistantChat, useDeepLink, type Choice } from './useAssistantChat'

const noop = () => {}

const topBtn = 'flex min-h-9 items-center gap-2 rounded-[10px] px-3 text-[0.8125rem] font-bold text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-signal aria-expanded:bg-paper-soft aria-expanded:text-ink'

/**
 * «Assistente»: the assistant as a full page of one organization's area (ADR 0022). The address says which
 * conversation is open; without an id it is a new one.
 */
export function AssistantPage() {
  // Keyed by organization: drafts and a send in flight must not carry over to another client's page.
  const { org = '' } = useParams()
  return <AssistantPageBody key={org} />
}

function AssistantPageBody() {
  // The slug comes from the address: it is there even before the host knows the organization.
  const { org = '', conversationId } = useParams()
  const { pathname } = useLocation()
  const navigate = useNavigate()
  const toast = useToast()
  const base = `${areaBase(pathname)}/${encodeURIComponent(org)}/${ASSISTANT_PATH}`
  const current = conversationId ?? null

  // Answers arrive after an await: they must see the address of now, and never pull someone back to a page they left.
  const latest = useRef(current)
  latest.current = current
  const mounted = useRef(true)
  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])
  // The conversation created here is not asked for again: the server just returned it.
  const createdId = useRef<string | null>(null)
  useEffect(() => {
    // Left behind: opened by its address later, it is looked for like any other.
    if (createdId.current !== current) createdId.current = null
  }, [current])

  const setChoice = (next: Choice | ((c: Choice) => Choice), created = false) => {
    if (!mounted.current) return
    const target = (typeof next === 'function' ? next(latest.current) : next) ?? null
    if (target === latest.current) return
    if (created) createdId.current = target
    latest.current = target
    // A created conversation takes the place of the new one, and a deleted one must not stay in the history.
    navigate(target ? `${base}/${target}` : base, { replace: created || typeof next === 'function' })
  }

  // No route: the assistant page itself says nothing about what the person is working on.
  const { list, active, nav, thread } = useAssistantChat({ enabled: true, choice: current, setChoice, route: undefined })

  const [gone] = useState(() => () => toast.show(GONE, 'info'))
  const leave = () => {
    gone()
    navigate(base, { replace: true })
  }
  const wanted = current === createdId.current ? null : current
  useDeepLink(list, wanted, noop, noop, leave)

  const retry = () => void list.refetch().then(({ data }) => {
    if (wanted && data && !data.conversations.some((c) => c.id === wanted)) leave()
  })

  let body: ReactNode
  if (list.isPending || (current && !active && list.isFetching)) body = <ConversationsLoading />
  else if (list.isError) body = <ConversationsError error={list.error} onRetry={retry} />
  else body = <BriefingLayout expanded onAsk={askAboutFor(thread)}><ChatThread {...thread} layout="page" /></BriefingLayout>

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {/* The chat is the page: the title is only for screen readers and for the focus after navigating. */}
      <h1 className="sr-only">Assistente</h1>
      <div className="flex justify-end gap-1.5 px-7 pb-1 pt-[22px] max-md:px-3 max-md:pt-2">
        <HistoryMenu {...nav}>
          <button type="button" className={topBtn}><History className="size-4" aria-hidden />Histórico</button>
        </HistoryMenu>
        <button type="button" onClick={nav.onAdd} className={topBtn}><SquarePen className="size-4" aria-hidden />Nova conversa</button>
      </div>
      <div className="flex min-h-0 flex-1">{body}</div>
    </div>
  )
}
