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
export type ContinueBody = Schemas['ContinueActionRequest']
export type ActionOutcome = Schemas['ActionResultRequest']['outcome']
export type SourceExcerpt = Schemas['SourceExcerpt']
export type HandoffInboxItem = Schemas['HandoffInboxItem']
export type PolicyType = Schemas['PolicyType']
export type PolicyDraftBody = Schemas['PolicyDraftRequest']
export type FeedbackBody = Schemas['MessageFeedbackRequest']
export type FeedbackRating = FeedbackBody['rating']
export type FeedbackReason = NonNullable<FeedbackBody['reason']>

export const MAX_MESSAGE_LENGTH = 1000
/** A reviewed reply's text: the contract's `ReviewConversationRequest.editedText` maxLength. */
export const MAX_EDITED_LENGTH = 20000
/** One answer of a guided policy draft: the contract's `PolicyDraftRequest` answer maxLength (RNF13: kept short). */
export const MAX_ANSWER_LENGTH = 500
/** How often the consultant's inbox is refreshed. */
export const INBOX_POLL_MS = 30000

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
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE'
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

/** A consultant writes in a handed off conversation. */
export function useConsultantReply() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; text: string }, Conversation>(
    ({ id, text }) => ({ path: `${BASE}/${id}/reply`, method: 'POST', body: { text } }),
    store,
  )
}

/** The owner asks for the consulting team: the conversation is handed off and the team answers in the chat (ADR 0025). */
export function useHandoff() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string }, Conversation>(
    ({ id }) => ({ path: `${BASE}/${id}/handoff`, method: 'POST', body: {} }),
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
  return useAssistantMutation<{ id: string; actionId: string; outcome: ActionOutcome; params?: Record<string, unknown> }, Conversation>(
    ({ id, actionId, outcome, params }) => ({
      path: `${BASE}/${id}/actions/${actionId}/result`, method: 'POST', body: { outcome, ...(params && { params }) },
    }),
    store,
  )
}

/** The plain (non-stream) way for the assistant to go on after a confirmed card; `recordId` as the endpoint returned it. */
export function useContinueAction() {
  return useAssistantMutation<{ id: string; actionId: string; recordId?: string }, Conversation>(
    ({ id, actionId, recordId }) => ({
      path: `${BASE}/${id}/actions/${actionId}/continue`, method: 'POST', body: recordId ? { recordId } : {},
    }),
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

/** Rates an assistant reply (thumbs); rating again replaces the previous rating. The returned message replaces the old one. */
export function useRateMessage() {
  const queryClient = useQueryClient()
  return useAssistantMutation<{ conversationId: string; messageId: string; rating: FeedbackBody }, Message>(
    ({ conversationId, messageId, rating }) => ({ path: `${BASE}/${conversationId}/messages/${messageId}/feedback`, method: 'PUT', body: rating }),
    (message, { conversationId }) => {
      queryClient.setQueryData<ConversationList>(FULL_LIST_KEY, (list) => list && {
        ...list,
        conversations: list.conversations.map((c) => (c.id === conversationId
          ? { ...c, messages: c.messages.map((m) => (m.id === message.id ? message : m)) }
          : c)),
      })
      void queryClient.invalidateQueries({ queryKey: LIST_KEY })
    },
  )
}

/** The text of a legislation excerpt a reply cites. Fetched only while `reference` is set (a chip was clicked). */
export function useSourceExcerpt(reference: string | null) {
  return useApiQuery<SourceExcerpt>(['assistant', 'source'], `/assistant/sources?reference=${encodeURIComponent(reference ?? '')}`, {
    enabled: reference !== null,
    staleTime: 10 * 60 * 1000,
    retry: false,
  })
}

/**
 * The consultant's inbox: conversations waiting for a person, across the organizations of the portfolio (no
 * `X-Alinha-Tenant`, ADR 0010). Polled modestly, and only while `enabled` (a consultant is looking at the shell).
 */
export function useHandoffInbox(enabled: boolean) {
  return useApiQuery<HandoffInboxItem[]>(['assistant', 'handoffs'], '/assistant/handoffs', {
    enabled,
    refetchInterval: INBOX_POLL_MS,
    retry: false,
  })
}

/** The policies the assistant can draft, with their questions. Fetched only while `enabled`. */
export function usePolicies(enabled: boolean) {
  return useApiQuery<PolicyType[]>(['assistant', 'policies'], '/assistant/policies', { enabled, staleTime: 10 * 60 * 1000 })
}

/** Sends the answers of a guided policy draft; the reply comes back held for the consultant (RNF12). */
export function useDraftPolicy() {
  const store = useStoreConversation()
  return useAssistantMutation<{ id: string; draft: PolicyDraftBody }, Conversation>(
    ({ id, draft }) => ({ path: `${BASE}/${id}/policy-draft`, method: 'POST', body: draft }),
    store,
  )
}
