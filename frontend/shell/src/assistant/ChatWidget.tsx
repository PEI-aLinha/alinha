import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router'
import { History, Maximize2, SquarePen, X } from 'lucide-react'
import { useHost } from '@alinha/plugin-sdk'
import { useToast } from '@alinha/ui'
import { ASSISTANT_PATH } from '../routing/plugins'
import { areaPath, pageRoute } from './area'
import { AssistantMark } from './AssistantMark'
import { BriefingLayout, askAboutFor } from './BriefingLayout'
import { OpenBesideContext, PANE_PARAM } from './pane'
import { ChatThread } from './ChatThread'
import { HistoryMenu } from './ConversationNav'
import { CHAT_PARAM, ConversationsError, ConversationsLoading, GONE, useAssistantChat, useDeepLink, type Choice } from './useAssistantChat'

const TITLE = 'Assistente da aLinha'

/** Returns focus to where it was before the panel opened, and closes on Esc. */
function usePanelFocus(open: boolean, onClose: () => void) {
  const before = useRef<Element | null>(null)
  const close = useRef(onClose)
  close.current = onClose
  useEffect(() => {
    if (!open) return
    before.current = document.activeElement
    // An Esc the history or «+» menu already took closes only that menu.
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape' && !e.defaultPrevented) close.current() }
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('keydown', onKey)
      if (before.current instanceof HTMLElement) before.current.focus()
    }
  }, [open])
}

/** Whether the panel is open lives in the frame (AppFrame), which also draws the «Assistente IA» header button. */
export interface ChatWidgetProps {
  open: boolean
  onOpenChange: (open: boolean) => void
}

const headerBtn = 'grid size-9 flex-none place-items-center rounded-[10px] text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-signal aria-expanded:bg-paper-soft'

/**
 * The global AI chat (#350): a floating panel on every page of the client and consultant areas but «Assistente»
 * ([AssistantPage]), part of the shell (AI is the core's, ADR 0016). Conversations live on the server (the core's
 * `/api/assistant/conversations`) only.
 */
export function ChatWidget({ open, onOpenChange }: ChatWidgetProps) {
  const { organization } = useHost()
  const { pathname } = useLocation()
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const toast = useToast()
  const [choice, setChoice] = useState<Choice>(undefined)
  const route = pageRoute(pathname, organization?.slug)
  const { list, active, nav, thread } = useAssistantChat({ enabled: open, choice, setChoice, route })

  const [select] = useState(() => (id: string) => setChoice(id))
  const [openPanel] = useState(() => () => onOpenChange(true))
  const [onGone] = useState(() => () => toast.show(GONE, 'info'))
  // Not on the area's index: AreaHome sends that link to «Assistente», and the panel must not open on the way.
  useDeepLink(list, route ? params.get(CHAT_PARAM) : null, select, openPanel, onGone)
  usePanelFocus(open, () => onOpenChange(false))

  if (!open) return null

  const assistantAddress = () => areaPath(pathname, organization?.slug ?? '', active ? `${ASSISTANT_PATH}/${active.id}` : ASSISTANT_PATH)
  const expand = () => {
    onOpenChange(false)
    navigate(assistantAddress())
  }
  // The small chat floats over the page: to show a page beside it, it grows into the full-page assistant with that page open.
  const openBeside = (route: string) => {
    onOpenChange(false)
    navigate(`${assistantAddress()}?${PANE_PARAM}=${route}`)
  }

  let body: ReactNode
  if (list.isPending) body = <ConversationsLoading />
  else if (list.isError) body = <ConversationsError error={list.error} onRetry={() => void list.refetch()} />
  else body = <OpenBesideContext.Provider value={openBeside}><BriefingLayout expanded={false} onAsk={askAboutFor(thread)}><ChatThread {...thread} layout="compact" /></BriefingLayout></OpenBesideContext.Provider>

  return (
    <section
      role="dialog"
      aria-label={TITLE}
      className="fixed bottom-6 right-6 z-[90] flex h-[610px] max-h-[calc(100vh-48px)] w-[400px] max-w-[calc(100vw-48px)] flex-col overflow-hidden rounded-[18px] border border-line-soft bg-paper shadow-[0_24px_64px_rgb(var(--shadow-rgb)/0.18)] max-sm:bottom-3 max-sm:right-3 max-sm:h-[calc(100dvh-24px)] max-sm:max-h-none max-sm:w-[calc(100vw-24px)] max-sm:max-w-none"
    >
      <header className="flex items-center gap-2.5 border-b border-line-soft py-2 pl-4 pr-2">
        <AssistantMark size="sm" />
        <h2 className="min-w-0 flex-1 truncate text-[0.9375rem] font-extrabold">Assistente</h2>
        <HistoryMenu {...nav}>
          <button type="button" aria-label="Histórico" title="Histórico" className={headerBtn}><History className="size-[17px]" aria-hidden /></button>
        </HistoryMenu>
        <button type="button" onClick={nav.onAdd} aria-label="Nova conversa" title="Nova conversa" className={headerBtn}>
          <SquarePen className="size-[17px]" aria-hidden />
        </button>
        <button type="button" onClick={expand} aria-label="Abrir o assistente em página inteira" title="Abrir em página inteira" className={headerBtn}>
          <Maximize2 className="size-[17px]" aria-hidden />
        </button>
        <button type="button" onClick={() => onOpenChange(false)} aria-label="Fechar assistente" title="Fechar" className={headerBtn}>
          <X className="size-[17px]" aria-hidden />
        </button>
      </header>
      {body}
    </section>
  )
}
