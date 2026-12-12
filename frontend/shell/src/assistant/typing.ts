import { useCallback, useRef } from 'react'
import { useApiQuery, useHost } from '@alinha/plugin-sdk'
import type { components } from '@alinha/api-client'

/**
 * "Is writing..." (ADR 0026): a short-lived marker per role, polled. No SSE or WebSocket, nothing stored: a missed ping
 * or a failed poll just shows nobody typing.
 */
export type TypingRole = components['schemas']['ConversationTyping']['typing'][number]

/** At most one ping this often while someone types; the server's marker lives about twice as long. */
export const PING_INTERVAL_MS = 3000
/** How often the others' state is read, only with the conversation open and the tab visible. */
export const TYPING_POLL_MS = 2000

const none: readonly TypingRole[] = []

/** The roles writing in the conversation now, other than the caller's own. Nothing for a conversation not saved yet. */
export function useOthersTyping(conversationId: string | undefined): readonly TypingRole[] {
  const query = useApiQuery<components['schemas']['ConversationTyping']>(
    ['assistant', 'typing'],
    `/assistant/conversations/${conversationId ?? ''}/typing`,
    {
      enabled: conversationId !== undefined,
      refetchInterval: TYPING_POLL_MS,
      refetchIntervalInBackground: false,
      retry: false,
      gcTime: 0,
    },
  )
  return conversationId !== undefined && query.data ? query.data.typing : none
}

/** A throttled ping: call it on every keystroke, it posts at most every [PING_INTERVAL_MS] and never throws. */
export function useTypingPing(conversationId: string | undefined): () => void {
  const { api } = useHost()
  const last = useRef({ id: conversationId, at: Number.NEGATIVE_INFINITY })
  return useCallback(() => {
    if (conversationId === undefined) return
    const now = Date.now()
    if (last.current.id === conversationId && now - last.current.at < PING_INTERVAL_MS) return
    last.current = { id: conversationId, at: now }
    void Promise.resolve(api(`/assistant/conversations/${conversationId}/typing`, { method: 'POST' })).catch(() => undefined)
  }, [api, conversationId])
}
