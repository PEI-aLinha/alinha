import { createContext, useContext } from 'react'

/**
 * What a card reports to the thread once the person confirmed it and the core recorded it as `executed`: the assistant
 * may go on by itself (ADR 0023, amendment). [recordId] is the `id` the operation's endpoint returned for the record it
 * created, only when it is a UUID; the core reads nothing else from the browser.
 */
export interface ContinueRequest {
  conversationId: string
  actionId: string
  recordId: string | undefined
}

const Continuation = createContext<((request: ContinueRequest) => void) | null>(null)

/** Provided by the chat; without one (a card shown elsewhere) a confirmed card just ends. */
export const ContinuationProvider = Continuation.Provider

export const useContinuation = () => useContext(Continuation)

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/** The id of the record an endpoint returned, or undefined: any other field of the response is never read. */
export function createdRecordId(response: unknown): string | undefined {
  if (typeof response !== 'object' || response === null) return undefined
  const id = (response as { id?: unknown }).id
  return typeof id === 'string' && UUID.test(id) ? id : undefined
}
