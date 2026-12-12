import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'
import type { components } from '@alinha/api-client'
import { streamPost, useStreamRunner } from '../stream'

/** The portfolio assistant's REST contract (ADR 0028): read-only, across the consultant's clients, no organization. */
type Schemas = components['schemas']

export type PortfolioConversation = Schemas['PortfolioConversation']
export type PortfolioConversationList = Schemas['PortfolioConversationList']
export type PortfolioMessage = Schemas['PortfolioMessage']

export const MAX_PORTFOLIO_QUESTION = 1000

const BASE = '/assistant/portfolio/conversations'
const LIST_KEY = ['assistant', 'portfolio']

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
