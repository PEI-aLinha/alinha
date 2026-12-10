import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'
import type { components } from '@alinha/api-client'

/** The assistant's REST contract (backend: the core's pt.alinha.core.aigateway.internal.conversation, issue #350). */

type Schemas = components['schemas']

/** Generated from contracts/openapi/alinha.yaml (`pnpm gen:api`), so `check:api` catches a contract change. */
export type Conversation = Schemas['Conversation']
export type ConversationList = Schemas['ConversationList']
export type Message = Schemas['ConversationMessage']
export type OrganizationSource = Schemas['OrganizationSource']
export type ReviewBody = Schemas['ReviewConversationRequest']
export type ConversationKind = Conversation['kind']
export type ConversationStatus = Conversation['status']
export type MessageRole = Message['role']
export type ProposedAction = Schemas['ProposedAction']
export type ActionOutcome = Schemas['ActionResultRequest']['outcome']

export const MAX_MESSAGE_LENGTH = 1000
/** A reviewed reply's text: the contract's `ReviewConversationRequest.editedText` maxLength. */
export const MAX_EDITED_LENGTH = 20000

const BASE = '/assistant/conversations'
const LIST_KEY = ['assistant', 'conversations']
/** `useApiQuery` appends the path to the key. */
const FULL_LIST_KEY = [...LIST_KEY, BASE]

/**
 * The caller's conversations. Fetched only while `enabled` (the panel is open): a closed panel costs no request on
 * every page load. `refetch()` still works when disabled, for a `?chat=` link.
 */
export function useConversations(enabled = true, choice: string | null | undefined = undefined) {
  return useApiQuery<ConversationList>(LIST_KEY, BASE, {
    enabled,
    // A consultant's reply (or the hand back) must show up without a reload, so a conversation that waits for a person
    // is polled. Only while the panel is open (a disabled query never polls) and only for that conversation's states.
    refetchInterval: (query) => {
      const active = activeConversation(query.state.data?.conversations ?? [], choice)
      return active && WAITING.includes(active.status) ? POLL_MS : false
    },
  })
}

/** How often a conversation waiting for a person is refreshed. */
export const POLL_MS = 8000
const WAITING: readonly ConversationStatus[] = ['handed_off', 'awaiting_review']

/**
 * The conversation the panel shows. `choice`: undefined = none chosen yet (the newest), null = a new conversation,
 * otherwise the id of the one chosen.
 */
export function activeConversation(all: readonly Conversation[], choice: string | null | undefined): Conversation | undefined {
  if (choice === null) return undefined
  return all.find((c) => c.id === choice) ?? (choice === undefined ? all[0] : undefined)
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

/** `route` is the page the person is on, relative to the area (`risks`); see `pageRoute`. */
export function useSendMessage() {
  return useAssistantMutation<{ id: string; text: string; route?: string }, Conversation>(({ id, text, route }) => ({
    path: `${BASE}/${id}/messages`, method: 'POST', body: { text, ...(route ? { page: { route } } : {}) },
  }))
}

/** The owner passes the conversation to the organization's consultant (one click). */
export function useHandoff() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; note?: string }, Conversation>(
    ({ id, note }) => ({ path: `${BASE}/${id}/handoff`, method: 'POST', body: note ? { note } : {} }),
    store,
  )
}

/** A consultant writes in a handed off conversation. */
export function useConsultantReply() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; text: string }, Conversation>(
    ({ id, text }) => ({ path: `${BASE}/${id}/reply`, method: 'POST', body: { text } }),
    store,
  )
}

/** A consultant gives the conversation back to the assistant. */
export function useHandback() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string }, Conversation>(
    ({ id }) => ({ path: `${BASE}/${id}/handback`, method: 'POST' }),
    store,
  )
}

/** Tells the core what the person did with a proposed action (the state is final). */
export function useActionResult() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; actionId: string; outcome: ActionOutcome }, Conversation>(
    ({ id, actionId, outcome }) => ({ path: `${BASE}/${id}/actions/${actionId}/result`, method: 'POST', body: { outcome } }),
    store,
  )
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
