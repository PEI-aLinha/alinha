import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'
import type { components } from '@alinha/api-client'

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

/** Creates the conversation when there is none yet, then sends the question: nothing is sent to a tenant. */
export function useAskPortfolio() {
  const { api } = useHost()
  const queryClient = useQueryClient()
  return useMutation<PortfolioConversation, Error, { id?: string; text: string }>({
    mutationFn: async ({ id, text }) => {
      const conversationId = id ?? (await api<PortfolioConversation>(BASE, { method: 'POST' })).id
      return api<PortfolioConversation>(`${BASE}/${conversationId}/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text }),
      })
    },
    onSuccess: () => queryClient.invalidateQueries({ queryKey: LIST_KEY }),
  })
}

export function useDeletePortfolioConversation() {
  const { api } = useHost()
  const queryClient = useQueryClient()
  return useMutation<void, Error, string>({
    mutationFn: (id) => api<void>(`${BASE}/${id}`, { method: 'DELETE' }),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: LIST_KEY }),
  })
}
