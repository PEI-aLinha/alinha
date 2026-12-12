import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useNavigate } from 'react-router'
import { History, SquarePen } from 'lucide-react'
import { useToast } from '@alinha/ui'
import { BriefingLayout, askAboutFor } from './BriefingLayout'
import { ChatThread, type ChatThreadProps } from './ChatThread'
import { HistoryMenu, type ConversationNavProps } from './ConversationNav'
import { ConversationsError, ConversationsLoading, GONE, useDeepLink, type Choice, type DeepLinkList } from './useAssistantChat'

const noop = () => {}

const topBtn = 'flex min-h-9 items-center gap-2 rounded-[10px] px-3 text-[0.8125rem] font-bold text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-signal aria-expanded:bg-paper-soft aria-expanded:text-ink'

/** What a chat source (per client or portfolio) gives the page: the same shape for both, so one UI serves both. */
export interface ChatSource {
  list: Omit<DeepLinkList, 'refetch'> & {
    isPending: boolean
    isError: boolean
    error: unknown
    refetch: () => Promise<{ data?: { conversations: readonly { id: string }[] } }>
  }
  active: unknown
  nav: ConversationNavProps
  thread: Omit<ChatThreadProps, 'layout'>
}

export interface ChatPageProps {
  /** Where the conversations live (`/org/acme/assistant`, `/portfolio/assistant`). */
  base: string
  /** The conversation the address names; null: a new one. */
  current: string | null
  /** Called on every render with the same function: it is a hook. */
  useChat: (input: { choice: Choice; setChoice: (next: Choice | ((c: Choice) => Choice), created?: boolean) => void }) => ChatSource
}

/**
 * «Assistente» as a full page: the history menu, the thread and the composer. Shared by the organization's assistant
 * and the portfolio one (ADR 0028), which only differ in where the conversations come from.
 */
export function ChatPage({ base, current, useChat }: ChatPageProps) {
  const navigate = useNavigate()
  const toast = useToast()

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

  const { list, active, nav, thread } = useChat({ choice: current === null ? null : current, setChoice })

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
