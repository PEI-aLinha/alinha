import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useLocation, useSearchParams } from 'react-router'
import { Maximize2, Minimize2, Minus, Sparkles } from 'lucide-react'
import { useHost } from '@alinha/plugin-sdk'
import { cn, useToast } from '@alinha/ui'
import { pageRoute } from './area'
import { ChatThread } from './ChatThread'
import { ConversationSidebar, ConversationTabs } from './ConversationNav'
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
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') close.current() }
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

/**
 * The global AI chat (#350): a floating panel (or full screen, with the conversations on the left) on every page of
 * the client and consultant areas but «Conversas» ([AssistantPage]), part of the shell (AI is the core's, ADR 0016).
 * Conversations live on the server (the core's `/api/assistant/conversations`) only.
 */
export function ChatWidget({ open, onOpenChange }: ChatWidgetProps) {
  const { organization } = useHost()
  const { pathname } = useLocation()
  const [params] = useSearchParams()
  const toast = useToast()
  const [choice, setChoice] = useState<Choice>(undefined)
  const [expanded, setExpanded] = useState(false)
  const route = pageRoute(pathname, organization?.slug)
  const { list, nav, thread } = useAssistantChat({ enabled: open, choice, setChoice, route })

  const [select] = useState(() => (id: string) => setChoice(id))
  const [openPanel] = useState(() => () => onOpenChange(true))
  const [onGone] = useState(() => () => toast.show(GONE, 'info'))
  // Not on the area's index: AreaHome sends that link to «Conversas», and the panel must not open on the way.
  useDeepLink(list, route ? params.get(CHAT_PARAM) : null, select, openPanel, onGone)
  usePanelFocus(open, () => onOpenChange(false))

  if (!open) return null

  let body: ReactNode
  if (list.isPending) body = <ConversationsLoading />
  else if (list.isError) body = <ConversationsError error={list.error} onRetry={() => void list.refetch()} />
  else {
    const messages = <ChatThread {...thread} layout={expanded ? 'expanded' : 'compact'} />
    body = expanded
      ? <div className="flex min-h-0 flex-1"><ConversationSidebar {...nav} />{messages}</div>
      : <><ConversationTabs {...nav} /><div className="flex min-h-0 flex-1">{messages}</div></>
  }

  const headerBtn = 'flex size-11 items-center justify-center rounded-[10px] text-white/80 hover:bg-white/10 focus-visible:outline-2 focus-visible:outline-white'
  return (
    <section
      role="dialog"
      aria-label={TITLE}
      className={cn('flex flex-col overflow-hidden bg-paper', expanded
        ? 'fixed inset-0 z-[90] h-dvh w-dvw'
        : 'fixed bottom-6 right-6 z-[90] h-[640px] max-h-[calc(100vh-48px)] w-[400px] max-w-[calc(100vw-48px)] rounded-[20px] border border-brand-soft shadow-[0_24px_60px_rgb(var(--shadow-rgb)/0.22)] max-sm:bottom-3 max-sm:right-3 max-sm:h-[calc(100vh-24px)] max-sm:w-[calc(100vw-24px)] max-sm:max-w-none')}
    >
      <header className="flex items-center gap-3 bg-brand py-4 pl-[18px] pr-3 text-white">
        <span className="flex size-9 flex-none items-center justify-center rounded-full bg-white/20" aria-hidden><Sparkles className="size-[18px]" /></span>
        <div className="flex min-w-0 flex-1 flex-col gap-0.5">
          <h2 className="text-[0.9375rem] font-extrabold">{TITLE}</h2>
          <span className="text-[0.75rem] font-semibold text-white/75">NIS2 · Ajuda na plataforma</span>
        </div>
        <button type="button" onClick={() => setExpanded((v) => !v)} aria-pressed={expanded}
          aria-label={expanded ? 'Reduzir assistente' : 'Expandir assistente'} className={cn(headerBtn, 'max-md:hidden')}>
          {expanded ? <Minimize2 className="size-[18px]" aria-hidden /> : <Maximize2 className="size-[18px]" aria-hidden />}
        </button>
        <button type="button" onClick={() => onOpenChange(false)} aria-label="Fechar assistente" className={headerBtn}>
          <Minus className="size-[18px]" aria-hidden />
        </button>
      </header>
      {body}
    </section>
  )
}
