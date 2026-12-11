import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router'
import { useHost } from '@alinha/plugin-sdk'
import { PageHeader, useToast } from '@alinha/ui'
import { ASSISTANT_PATH } from '../routing/plugins'
import { areaBase } from './area'
import { ChatThread } from './ChatThread'
import { ConversationSidebar, ConversationTabs } from './ConversationNav'
import { ConversationsError, ConversationsLoading, GONE, useAssistantChat, useDeepLink, type Choice } from './useAssistantChat'

const noop = () => {}

/**
 * «Conversas»: the assistant as a full page of one organization's area (ADR 0022). The address says which
 * conversation is open; without an id it is a new one.
 */
export function AssistantPage() {
  const { conversationId } = useParams()
  const { organization } = useHost()
  const { pathname } = useLocation()
  const navigate = useNavigate()
  const toast = useToast()
  const base = `${areaBase(pathname)}/${organization?.slug ?? ''}/${ASSISTANT_PATH}`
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
  else body = <ChatThread {...thread} layout="page" />

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <div className="border-b border-line-soft px-8 py-4 max-md:px-5 max-md:py-3">
        <PageHeader title="Conversas" />
      </div>
      <div className="flex min-h-0 flex-1">
        <ConversationSidebar {...nav} />
        <div className="flex min-w-0 flex-1 flex-col">
          <div className="md:hidden"><ConversationTabs {...nav} /></div>
          <div className="flex min-h-0 flex-1">{body}</div>
        </div>
      </div>
    </div>
  )
}
