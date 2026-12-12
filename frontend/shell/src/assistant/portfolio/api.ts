import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'
import type { ActionOutcome, ProposedAction } from '../api'
import type { components } from '@alinha/api-client'
import { streamPost, useStreamRunner } from '../stream'

/** The portfolio assistant's REST contract (ADR 0028): read-only, across the consultant's clients, no organization. */
type Schemas = components['schemas']

export type PortfolioConversation = Schemas['PortfolioConversation']
export type PortfolioConversationList = Schemas['PortfolioConversationList']
export type PortfolioMessage = Schemas['PortfolioMessage']

/** A card of the portfolio assistant: the usual card, naming the client it is for (ADR 0030). */
export type PortfolioAction = ProposedAction & { organizationId: string; organizationName: string }

export const MAX_PORTFOLIO_QUESTION = 1000

const BASE = '/assistant/portfolio/conversations'
export const PORTFOLIO_LIST_KEY = ['assistant', 'portfolio']
const LIST_KEY = PORTFOLIO_LIST_KEY
/** `useApiQuery` appends the path to the key. */
export const PORTFOLIO_FULL_LIST_KEY = [...PORTFOLIO_LIST_KEY, BASE]

export function usePortfolioConversations() {
  return useApiQuery<PortfolioConversationList>(LIST_KEY, BASE)
}

/**
 * Creates the conversation when there is none yet, then sends the question: nothing is sent to a tenant. The answer
 * comes as a stream that reports the tools it runs (`stage`, `done`), and falls back to the plain endpoint when the
 * stream cannot be used (ADR 0028, ADR 0020).
 */
export function useAskPortfolio() {
  const { api } = useHost()
  const queryClient = useQueryClient()
  const { run, stage, done } = useStreamRunner()
  const mutation = useMutation<PortfolioConversation, Error, { id?: string; text: string }>({
    mutationFn: async ({ id, text }) => {
      const conversationId = id ?? (await api<PortfolioConversation>(BASE, { method: 'POST' })).id
      return run(
        (onStage) => streamPost<PortfolioConversation>({ tenantId: null, path: `${BASE}/${conversationId}/messages/stream`, body: { text }, onStage }),
        () => api<PortfolioConversation>(`${BASE}/${conversationId}/messages`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ text }),
        }),
      )
    },
    onSuccess: () => queryClient.invalidateQueries({ queryKey: LIST_KEY }),
  })
  return { ...mutation, stage, done }
}

export function useDeletePortfolioConversation() {
  const { api } = useHost()
  const queryClient = useQueryClient()
  return useMutation<void, Error, string>({
    mutationFn: (id) => api<void>(`${BASE}/${id}`, { method: 'DELETE' }),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: LIST_KEY }),
  })
}

/** Tells the core what the consultant did with a card of a conversation; the updated conversation replaces the cached one. */
export function usePortfolioActionResult() {
  const { api } = useHost()
  const queryClient = useQueryClient()
  return useMutation<PortfolioConversation, Error, { id: string; actionId: string; outcome: ActionOutcome; params?: Record<string, unknown> }>({
    mutationFn: ({ id, actionId, outcome, params }) => api<PortfolioConversation>(`${BASE}/${id}/actions/${actionId}/result`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ outcome, ...(params && { params }) }),
    }),
    onSuccess: (conversation) => queryClient.setQueryData<PortfolioConversationList>(PORTFOLIO_FULL_LIST_KEY, (list) => list && ({
      conversations: list.conversations.map((c) => (c.id === conversation.id ? conversation : c)),
    })),
  })
}
