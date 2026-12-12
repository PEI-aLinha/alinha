import { useEffect, useRef, useState } from 'react'
import { ApiError, errorMessage, isAiUnavailable, useHost } from '@alinha/plugin-sdk'
import { ErrorState, SkeletonRows, useToast } from '@alinha/ui'
import {
  activeConversation, useConsultantReply, useConversations, useCreateConversation, useDeleteConversation, useHandback, useHandoff,
  useDraftPolicy, useRenameConversation, useReviewConversation, useStoreConversation, type Conversation,
  type PolicyDraftBody, type ReviewBody,
} from './api'
import type { ChatThreadProps } from './ChatThread'
import type { ContinueRequest } from './continuation'
import type { ConversationNavProps } from './ConversationNav'
import { useStreamedSend } from './stream'
import { audienceOf, greetingFor, suggestionsFor, type Suggestion } from './suggestions'

/** `?chat=<id>` (links in notifications) opens the assistant on that conversation. */
export const CHAT_PARAM = 'chat'

export const GONE = 'Esta conversa já não existe.'

/** Draft key of the new, not yet saved conversation. */
const NEW = 'new'

const COULD_NOT_CONTINUE = 'O assistente não conseguiu continuar. Pode pedir-lhe o passo seguinte.'
const UNAVAILABLE = 'O assistente não está disponível neste momento. A sua pergunta não foi enviada: tente de novo daqui a pouco.'

export function Failure({ error }: { error: unknown }) {
  const unavailable = isAiUnavailable(error) || (error instanceof ApiError && error.status === 503)
  return (
    <p role="alert" className="rounded-[10px] border border-line bg-paper-soft px-3 py-2 text-[0.8125rem] font-semibold text-ink-soft">
      {unavailable ? UNAVAILABLE : errorMessage(error)}
    </p>
  )
}

export function ConversationsLoading() {
  return <div className="flex-1 p-6"><SkeletonRows rows={3} label="A carregar as conversas…" /></div>
}

export function ConversationsError({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  return <div className="flex flex-1 items-center justify-center p-6"><ErrorState error={error} onRetry={onRetry} /></div>
}

export interface DeepLinkList {
  data?: { conversations: readonly { id: string }[] }
  dataUpdatedAt: number
  errorUpdatedAt: number
  isFetching: boolean
  refetch: () => Promise<unknown>
}

/**
 * Opens the conversation `wanted` names (from a link). The cached list may be stale (a notification about a
 * conversation created or reviewed since), so the list is fetched again first and only a list fetched after the link
 * was followed decides.
 */
export function useDeepLink(
  list: DeepLinkList,
  wanted: string | null,
  select: (id: string) => void,
  open: () => void,
  onGone: () => void,
) {
  const handled = useRef<string | null>(null)
  const requested = useRef<{ id: string; at: number } | null>(null)
  const { refetch, isFetching, dataUpdatedAt, errorUpdatedAt, data } = list
  useEffect(() => {
    // The link was left: following the same one again asks again (the conversation may be gone by then).
    if (!wanted) {
      handled.current = null
      requested.current = null
      return
    }
    if (handled.current === wanted || requested.current?.id === wanted) return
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

/** undefined: none chosen yet (the newest); null: a new conversation. */
export type Choice = string | null | undefined

export interface AssistantChatInput {
  /** Fetch the conversations (a closed panel costs no request). */
  enabled: boolean
  choice: Choice
  /** `created`: the conversation was just created here, from the one on screen. */
  setChoice: (next: Choice | ((current: Choice) => Choice), created?: boolean) => void
  /** The page the person is on, relative to the area, sent with a question. */
  route: string | undefined
}

/** The conversations and what the person can do with them, shared by the floating panel and the «Assistente» page. */
export function useAssistantChat({ enabled, choice, setChoice, route }: AssistantChatInput) {
  const { can, organization, user } = useHost()
  const toast = useToast()
  const canReview = can('conversation', 'review')
  const audience = audienceOf({ roles: user?.roles ?? [], canReview, hasOrganization: organization !== null })
  const list = useConversations(enabled, choice)
  const store = useStoreConversation()
  const create = useCreateConversation()
  const sendMessage = useStreamedSend()
  const rename = useRenameConversation()
  const remove = useDeleteConversation()
  const review = useReviewConversation()
  const consultantReply = useConsultantReply()
  const handback = useHandback()
  const handoff = useHandoff()
  const draftPolicy = useDraftPolicy()

  const [drafts, setDrafts] = useState<Readonly<Record<string, string>>>({})
  const [pending, setPending] = useState<{ keys: readonly string[]; text: string } | null>(null)
  const [failure, setFailure] = useState<{ key: string; error: unknown } | null>(null)

  const all = list.data?.conversations ?? []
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
        store(created)
        setChoice(created.id, true)
        id = created.id
        target = created.id
      }
      store(await sendMessage.send({ id: id as string, text, route }))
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
      setChoice(created.id, true)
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
  const askForTeam = () => handoff.mutateAsync({ id: (active as Conversation).id })
  const giveBack = () => handback.mutateAsync({ id: (active as Conversation).id })
  const submitPolicy = (draft: PolicyDraftBody) => draftPolicy.mutateAsync({ id: (active as Conversation).id, draft })
  const approve = (body: ReviewBody) => review.mutateAsync({ id: (active as Conversation).id, review: body })

  /** Everything the thread needs but its layout. */
  const thread: Omit<ChatThreadProps, 'layout'> = {
    conversation: active,
    canReview,
    suggestions: suggestionsFor(audience),
    greeting: greetingFor(audience),
    draft: drafts[key] ?? '',
    onDraftChange: (text) => setDraft(key, text),
    onSend: (text, s) => void send(text, s),
    onContinue: (request) => void continueAfter(request),
    onPolicyDraft: submitPolicy,
    onStartPolicy: () => void startPolicy(),
    onApprove: approve,
    startingPolicy: create.isPending,
    onReply: reply,
    onHandback: giveBack,
    onHandoff: askForTeam,
    pendingText: pending?.keys.includes(key) ? pending.text : null,
    stage: pending?.keys.includes(key) ? sendMessage.stage : null,
    done: pending?.keys.includes(key) ? sendMessage.done : [],
    failure: failure?.key === key ? <Failure error={failure.error} /> : null,
  }

  return { list, active, nav, thread }
}
