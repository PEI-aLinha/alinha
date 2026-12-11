import { useEffect, useRef, useState, type ReactNode } from 'react'
import { useLocation, useSearchParams } from 'react-router'
import { Maximize2, Minimize2, Minus, Sparkles } from 'lucide-react'
import { ApiError, errorMessage, isAiUnavailable, useHost } from '@alinha/plugin-sdk'
import { ErrorState, SkeletonRows, cn, useToast } from '@alinha/ui'
import {
  activeConversation, useConsultantReply, useConversations, useCreateConversation, useDeleteConversation, useHandback,
  useDraftPolicy, useRenameConversation, useReviewConversation, useStoreConversation, type Conversation,
  type PolicyDraftBody, type ReviewBody,
} from './api'
import { pageRoute } from './area'
import { ContinuationProvider, type ContinueRequest } from './continuation'
import { BriefingLayout } from './BriefingLayout'
import { ChatThread } from './ChatThread'
import { ConversationSidebar, ConversationTabs, type ConversationNavProps } from './ConversationNav'
import { useStreamedSend } from './stream'
import { suggestionsFor, type Suggestion } from './suggestions'

const TITLE = 'Assistente da aLinha'
/** Draft key of the new, not yet saved conversation. */
const NEW = 'new'
/** `?chat=<id>` (links in notifications) opens the assistant on that conversation. */
export const CHAT_PARAM = 'chat'

const COULD_NOT_CONTINUE = 'O assistente não conseguiu continuar. Pode pedir-lhe o passo seguinte.'
const UNAVAILABLE = 'O assistente não está disponível neste momento. A sua pergunta não foi enviada: tente de novo daqui a pouco.'

function Failure({ error }: { error: unknown }) {
  const unavailable = isAiUnavailable(error) || (error instanceof ApiError && error.status === 503)
  return (
    <p role="alert" className="rounded-[10px] border border-line bg-paper-soft px-3 py-2 text-[0.8125rem] font-semibold text-ink-soft">
      {unavailable ? UNAVAILABLE : errorMessage(error)}
    </p>
  )
}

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

const GONE = 'Esta conversa já não existe.'

interface DeepLinkList {
  data?: { conversations: readonly Conversation[] }
  dataUpdatedAt: number
  errorUpdatedAt: number
  isFetching: boolean
  refetch: () => Promise<unknown>
}

/**
 * Opens the conversation named in `?chat=`. The cached list may be stale (a notification about a conversation created
 * or reviewed since), so the list is fetched again first and only a list fetched after the link was followed decides.
 */
function useDeepLink(list: DeepLinkList, select: (id: string) => void, open: () => void, onGone: () => void) {
  const [params] = useSearchParams()
  const wanted = params.get(CHAT_PARAM)
  const handled = useRef<string | null>(null)
  const requested = useRef<{ id: string; at: number } | null>(null)
  const { refetch, isFetching, dataUpdatedAt, errorUpdatedAt, data } = list
  useEffect(() => {
    if (!wanted || handled.current === wanted || requested.current?.id === wanted) return
    requested.current = { id: wanted, at: Date.now() }
    void refetch()
  }, [wanted, refetch])
  useEffect(() => {
    const request = requested.current
    if (!wanted || handled.current === wanted || request?.id !== wanted || isFetching) return
    if (Math.max(dataUpdatedAt, errorUpdatedAt) < request.at) return
    handled.current = wanted
    if (data?.conversations.some((c) => c.id === wanted)) select(wanted)
    else if (dataUpdatedAt >= request.at) onGone()
    open()
  }, [wanted, isFetching, dataUpdatedAt, errorUpdatedAt, data, select, open, onGone])
}

/** Whether the panel is open lives in the frame (AppFrame), which also draws the «Assistente IA» header button. */
export interface ChatWidgetProps {
  open: boolean
  onOpenChange: (open: boolean) => void
}

/**
 * The global AI chat (#350): a floating panel (or full screen, with the conversations on the left) on every page of
 * the client and consultant areas, part of the shell (AI is the core's, ADR 0016). Conversations live on the server
 * (the core's `/api/assistant/conversations`) only.
 */
export function ChatWidget({ open, onOpenChange }: ChatWidgetProps) {
  const { can, organization } = useHost()
  const { pathname } = useLocation()
  const toast = useToast()
  const canReview = can('conversation', 'review')
  /** undefined: none chosen yet (the newest); null: a new conversation. */
  const [choice, setChoice] = useState<string | null | undefined>(undefined)
  const list = useConversations(open, choice)
  const store = useStoreConversation()
  const create = useCreateConversation()
  const sendMessage = useStreamedSend()
  const rename = useRenameConversation()
  const remove = useDeleteConversation()
  const review = useReviewConversation()
  const consultantReply = useConsultantReply()
  const handback = useHandback()
  const draftPolicy = useDraftPolicy()

  const [expanded, setExpanded] = useState(false)
  const [drafts, setDrafts] = useState<Readonly<Record<string, string>>>({})
  const [pending, setPending] = useState<{ keys: readonly string[]; text: string } | null>(null)
  const [failure, setFailure] = useState<{ key: string; error: unknown } | null>(null)

  const conversations = list.data?.conversations
  const [select] = useState(() => (id: string) => setChoice(id))
  const [openPanel] = useState(() => () => onOpenChange(true))
  const [onGone] = useState(() => () => toast.show(GONE, 'info'))
  useDeepLink(list, select, openPanel, onGone)
  usePanelFocus(open, () => onOpenChange(false))

  if (!open) return null

  const all = conversations ?? []
  const active = activeConversation(all, choice)
  const key = active?.id ?? NEW
  const setDraft = (k: string, text: string) => setDrafts((d) => ({ ...d, [k]: text }))

  const send = async (raw: string, suggestion?: Suggestion) => {
    const text = raw.trim()
    if (!text || pending) return
    let target = key
    setPending({ keys: [key], text })
    setFailure(null)
    setDraft(target, '')
    try {
      let id = active?.id
      if (!active) {
        const created = await create.mutateAsync({ kind: 'question' })
        // Shown under both keys, so the question never blinks while the new conversation takes over.
        setPending({ keys: [key, created.id], text })
        setChoice(created.id)
        store(created)
        id = created.id
        target = created.id
      }
      store(await sendMessage.send({ id: id as string, text, route: pageRoute(pathname, organization?.slug) }))
    } catch (error) {
      // Never lose what the person typed.
      if (!suggestion) setDraft(target, text)
      setFailure({ key: target, error })
    } finally {
      setPending(null)
    }
  }

  /**
   * The person confirmed a card and the core recorded it: the assistant goes on in the same conversation. It shows as a
   * normal reply with the usual progress, and without a bubble of the person's, who wrote nothing. Skipped while another
   * message is being sent; a failure leaves the card as it is and says so.
   */
  const continueAfter = async ({ conversationId, actionId, recordId }: ContinueRequest) => {
    if (pending) return
    setPending({ keys: [conversationId], text: '' })
    try {
      store(await sendMessage.continueAfter({ id: conversationId, actionId, recordId }))
    } catch {
      toast.show(COULD_NOT_CONTINUE, 'info')
    } finally {
      setPending(null)
    }
  }

  /** Opens a new guided policy draft conversation (RF23). */
  const startPolicy = async () => {
    if (pending || create.isPending) return
    setFailure(null)
    try {
      const created = await create.mutateAsync({ kind: 'policy_draft' })
      store(created)
      setChoice(created.id)
    } catch (error) {
      setFailure({ key, error })
    }
  }

  const nav: ConversationNavProps = {
    conversations: all,
    activeId: active?.id ?? null,
    onSelect: (id) => { setChoice(id); setFailure(null) },
    onAdd: () => { setChoice(null); setFailure(null) },
    onRename: (id, topic) => rename.mutate({ id, topic }, { onError: (e) => toast.show(errorMessage(e), 'error') }),
    onDelete: (id) => remove.mutate({ id }, {
      onSuccess: () => setChoice((c) => (c === id ? undefined : c)),
      onError: (e) => toast.show(errorMessage(e), 'error'),
    }),
  }

  const reply = (text: string) => consultantReply.mutateAsync({ id: (active as Conversation).id, text })
  const giveBack = () => handback.mutateAsync({ id: (active as Conversation).id })
  const submitPolicy = (draft: PolicyDraftBody) => draftPolicy.mutateAsync({ id: (active as Conversation).id, draft })
  const approve = (body: ReviewBody) => review.mutateAsync({ id: (active as Conversation).id, review: body })

  // A briefing question goes to the composer, after what is already typed; it is never sent by itself.
  const composerOpen = !(canReview && active && !active.mine) && active?.kind !== 'policy_draft'
  const askAbout = composerOpen ? (text: string) => {
    setDraft(key, drafts[key] ? `${drafts[key]}\n${text}` : text)
    document.querySelector<HTMLTextAreaElement>('textarea[aria-label="A sua pergunta"]')?.focus()
  } : undefined

  let body: ReactNode
  if (list.isPending) body = <div className="p-6"><SkeletonRows rows={3} label="A carregar as conversas…" /></div>
  else if (list.isError) body = <div className="flex flex-1 items-center justify-center p-6"><ErrorState error={list.error} onRetry={() => void list.refetch()} /></div>
  else {
    const thread = (
      <ChatThread
        conversation={active}
        expanded={expanded}
        consultantEmail={list.data.consultantEmail}
        canReview={canReview}
        suggestions={suggestionsFor(canReview)}
        draft={drafts[key] ?? ''}
        onDraftChange={(text) => setDraft(key, text)}
        onSend={(text, s) => void send(text, s)}
        onPolicyDraft={submitPolicy}
        onStartPolicy={() => void startPolicy()}
        onApprove={approve}
        startingPolicy={create.isPending}
        onReply={reply}
        onHandback={giveBack}
        pendingText={pending?.keys.includes(key) ? pending.text : null}
        stage={pending?.keys.includes(key) ? sendMessage.stage : null}
        failure={failure?.key === key ? <Failure error={failure.error} /> : null}
      />
    )
    body = (
      <ContinuationProvider value={(request) => void continueAfter(request)}>
        {expanded
          ? <div className="flex min-h-0 flex-1"><ConversationSidebar {...nav} /><BriefingLayout expanded onAsk={askAbout}>{thread}</BriefingLayout></div>
          : <><ConversationTabs {...nav} /><div className="flex min-h-0 flex-1"><BriefingLayout expanded={false} onAsk={askAbout}>{thread}</BriefingLayout></div></>}
      </ContinuationProvider>
    )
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
