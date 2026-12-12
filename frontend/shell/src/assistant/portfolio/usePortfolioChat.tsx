import { useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { errorMessage } from '@alinha/plugin-sdk'
import { useToast } from '@alinha/ui'
import type { Conversation, Message } from '../api'
import type { ChatPageProps, ChatSource } from '../ChatPage'
import { Failure } from '../useAssistantChat'
import { PORTFOLIO_GREETING, PORTFOLIO_SUGGESTIONS, type Suggestion } from '../suggestions'
import {
  PORTFOLIO_FULL_LIST_KEY, useAskPortfolio, useDeletePortfolioConversation, usePortfolioConversations,
  type PortfolioConversation, type PortfolioConversationList, type PortfolioMessage,
} from './api'

/** The note shown inside the chat layout: what the portfolio assistant does for a client. */
export const PORTFOLIO_NOTE = 'Para registar ou alterar algo, diga a empresa: o assistente prepara a proposta e você confirma.'

const NEW = 'new'
const noop = () => {}
const asyncNoop = () => Promise.resolve()

function toMessage(m: PortfolioMessage): Message {
  const label = (kind: 'legislation' | 'organization') => m.sources.filter((s) => s.kind === kind)
  return {
    id: m.id, role: m.role, text: m.text, aiGenerated: m.aiGenerated, notAnswered: m.notAnswered, createdAt: m.createdAt,
    sources: label('legislation').map((s) => s.label ?? s.id),
    organizationSources: label('organization').map((s) => ({ id: s.id, label: s.label ?? s.id })),
    heldForReview: false, edited: false, answerKind: null, proposedActions: m.proposedActions ?? [],
  }
}

/** The portfolio conversation in the shape the shared chat components take: always the caller's own, never in review. */
export function toConversation(c: PortfolioConversation): Conversation {
  return {
    id: c.id, kind: 'question', topic: c.topic ?? null, status: 'open', mine: true,
    createdAt: c.updatedAt, updatedAt: c.updatedAt, messages: c.messages.map(toMessage),
  }
}

/** Keeps the question's conversation in the cached list, so it does not blink out while the list is fetched again. */
const upsert = (list: PortfolioConversationList | undefined, c: PortfolioConversation): PortfolioConversationList => ({
  conversations: [c, ...(list?.conversations ?? []).filter((x) => x.id !== c.id)],
})

/** The portfolio assistant as a [ChatSource]: the same chat UI as the organization's, consults, and proposes actions the consultant confirms (ADR 0028, 0030). */
export const usePortfolioChat: ChatPageProps['useChat'] = ({ choice, setChoice }): ChatSource => {
  const toast = useToast()
  const queryClient = useQueryClient()
  const list = usePortfolioConversations()
  const ask = useAskPortfolio()
  const remove = useDeletePortfolioConversation()
  const [drafts, setDrafts] = useState<Readonly<Record<string, string>>>({})
  const [pending, setPending] = useState<{ key: string; text: string } | null>(null)
  const [failure, setFailure] = useState<{ key: string; error: unknown } | null>(null)

  const all = (list.data?.conversations ?? []).map(toConversation)
  const active = choice === null ? undefined : all.find((c) => c.id === choice) ?? (choice === undefined ? all[0] : undefined)
  const key = active?.id ?? NEW
  const setDraft = (k: string, text: string) => setDrafts((d) => ({ ...d, [k]: text }))

  const send = async (raw: string, suggestion?: Suggestion) => {
    const text = raw.trim()
    if (!text || pending) return
    setPending({ key, text })
    setFailure(null)
    setDraft(key, '')
    try {
      const answered = await ask.mutateAsync({ id: active?.id, text })
      queryClient.setQueryData<PortfolioConversationList>(PORTFOLIO_FULL_LIST_KEY, (old) => upsert(old, answered))
      if (!active) setChoice(answered.id, true)
    } catch (error) {
      if (!suggestion) setDraft(key, text)
      setFailure({ key, error })
    } finally {
      setPending(null)
    }
  }

  const here = pending?.key === key
  return {
    list, active,
    nav: {
      conversations: all,
      activeId: active?.id ?? null,
      onSelect: (id) => { setChoice(id); setFailure(null) },
      onAdd: () => { setChoice(null); setFailure(null) },
      onDelete: (id) => remove.mutate(id, {
        onSuccess: () => setChoice((c) => (c === id ? undefined : c)),
        onError: (e) => toast.show(errorMessage(e), 'error'),
      }),
    },
    thread: {
      conversation: active, canReview: false, portfolio: true, note: PORTFOLIO_NOTE,
      suggestions: PORTFOLIO_SUGGESTIONS, greeting: PORTFOLIO_GREETING,
      draft: drafts[key] ?? '', onDraftChange: (text) => setDraft(key, text),
      onSend: (text, s) => void send(text, s),
      onPolicyDraft: asyncNoop, onStartPolicy: noop, onApprove: asyncNoop, startingPolicy: false,
      onReply: asyncNoop, onHandback: asyncNoop, onHandoff: asyncNoop,
      pendingText: here ? pending.text : null,
      stage: here ? ask.stage : null,
      done: here ? ask.done : [],
      failure: failure?.key === key ? <Failure error={failure.error} /> : null,
    },
  }
}
