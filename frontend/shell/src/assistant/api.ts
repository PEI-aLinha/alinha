import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'

/** The assistant's REST contract (backend: the core's pt.alinha.core.aigateway.internal.conversation, issue #350). */

export type ConversationKind = 'question' | 'policy_draft'
export type ConversationStatus = 'open' | 'awaiting_review' | 'reviewed'
export type MessageRole = 'user' | 'assistant' | 'consultant' | 'notice'

export interface OrganizationSource {
  id: string
  label: string
}

export interface Message {
  id: string
  role: MessageRole
  text: string
  sources: string[]
  /** Sections of the organization's own data the reply used (ADR 0017), e.g. { id: 'org:risks', label: 'Riscos' }. */
  organizationSources: OrganizationSource[]
  aiGenerated: boolean
  notAnswered: boolean
  heldForReview: boolean
  edited: boolean
  createdAt: string
}

export interface Conversation {
  id: string
  kind: ConversationKind
  topic: string | null
  status: ConversationStatus
  /** False when a consultant is looking at a client's conversation. */
  mine: boolean
  createdAt: string
  updatedAt: string
  messages: Message[]
}

export interface ConversationList {
  consultantEmail: string | null
  conversations: Conversation[]
}

export interface ReviewBody {
  editedText?: string
  message?: string
}

export const MAX_MESSAGE_LENGTH = 1000

const BASE = '/assistant/conversations'
const LIST_KEY = ['assistant', 'conversations']
/** `useApiQuery` appends the path to the key. */
const FULL_LIST_KEY = [...LIST_KEY, BASE]

export function useConversations() {
  return useApiQuery<ConversationList>(LIST_KEY, BASE)
}

/** Puts a conversation the server returned into the cached list (new ones first), without refetching. */
export function useStoreConversation() {
  const queryClient = useQueryClient()
  return (conversation: Conversation) =>
    queryClient.setQueryData<ConversationList>(FULL_LIST_KEY, (list) => {
      if (!list) return list
      const exists = list.conversations.some((c) => c.id === conversation.id)
      return {
        ...list,
        conversations: exists
          ? list.conversations.map((c) => (c.id === conversation.id ? conversation : c))
          : [conversation, ...list.conversations],
      }
    })
}

function useDropConversation() {
  const queryClient = useQueryClient()
  return (id: string) =>
    queryClient.setQueryData<ConversationList>(FULL_LIST_KEY, (list) =>
      list && { ...list, conversations: list.conversations.filter((c) => c.id !== id) })
}

interface Request {
  path: string
  method: 'POST' | 'PATCH' | 'DELETE'
  body?: unknown
}

/**
 * A write whose path holds the conversation id but whose body must not (`useApiMutation` sends its whole variable as
 * the body). JSON bodies carry `Content-Type: application/json`, or the core answers 415.
 */
function useAssistantMutation<TVars, TResult>(
  request: (vars: TVars) => Request,
  onSuccess?: (result: TResult, vars: TVars) => void,
) {
  const { api } = useHost()
  return useMutation<TResult, Error, TVars>({
    mutationFn: (vars) => {
      const { path, method, body } = request(vars)
      return api<TResult>(path, {
        method,
        ...(body === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
      })
    },
    onSuccess: (result, vars) => onSuccess?.(result, vars),
  })
}

export function useCreateConversation() {
  return useAssistantMutation<{ kind: ConversationKind }, Conversation>(({ kind }) => ({ path: BASE, method: 'POST', body: { kind } }))
}

export function useSendMessage() {
  return useAssistantMutation<{ id: string; text: string }, Conversation>(({ id, text }) => ({
    path: `${BASE}/${id}/messages`, method: 'POST', body: { text },
  }))
}

export function useRenameConversation() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; topic: string }, Conversation>(
    ({ id, topic }) => ({ path: `${BASE}/${id}`, method: 'PATCH', body: { topic } }),
    store,
  )
}

export function useDeleteConversation() {
  const drop = useDropConversation()
  return useAssistantMutation<{ id: string }, void>(
    ({ id }) => ({ path: `${BASE}/${id}`, method: 'DELETE' }),
    (_, { id }) => drop(id),
  )
}

export function useReviewConversation() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; review: ReviewBody }, Conversation>(
    ({ id, review }) => ({ path: `${BASE}/${id}/review`, method: 'POST', body: review }),
    store,
  )
}
