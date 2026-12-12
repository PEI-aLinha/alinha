import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError, useHost, type Problem } from '@alinha/plugin-sdk'
import { API_REQUEST, withCsrf } from '../http'
import { TENANT_HEADER } from '../host'
import { useContinueAction, useSendMessage, type Conversation } from './api'

/**
 * Progress of a sent message (ADR 0020). The core streams only where it is in its own pipeline, never model tokens:
 * the reply is validated and stored before any of it is sent, and arrives whole as the last event.
 */
type FixedStage = 'retrieving' | 'drafting' | 'verifying'

/**
 * `consulting` is a tool running (ADR 0023, 0027): the core writes its text (the tool's own progress text, or «A consultar:
 * <tool>»), never the model. `step` counts the tools of the turn from 1.
 */
export type Stage = FixedStage | { readonly consulting: string; readonly step?: number }

/** What the person reads while they wait (European Portuguese, plain). */
const STAGE_LABEL: Readonly<Record<FixedStage, string>> = {
  retrieving: 'A procurar na legislação…',
  drafting: 'A redigir a resposta…',
  verifying: 'A verificar as fontes…',
}

export const stageLabel = (stage: Stage): string => (typeof stage === 'string' ? STAGE_LABEL[stage] : stage.consulting)

/** The stage of a `status` event, or null for one this shell does not know. */
function toStage({ stage, label, step }: Record<string, unknown>): Stage | null {
  if (stage === 'retrieving' || stage === 'drafting' || stage === 'verifying') return stage
  if (stage !== 'consulting' || typeof label !== 'string' || !label) return null
  return typeof step === 'number' && Number.isInteger(step) && step > 0 ? { consulting: label, step } : { consulting: label }
}

/** The stream could not be used before any event arrived: the plain endpoint answers instead. */
export class StreamUnavailableError extends Error {
  constructor(reason: string, options?: { cause?: unknown }) {
    super(`The message stream is unavailable: ${reason}`, options)
    this.name = 'StreamUnavailableError'
  }
}

interface SseEvent { event: string; data: string }

/** Splits Server-Sent Events out of text chunks: blocks end with a blank line, `data` lines of a block are joined. */
export function parseEvents(buffer: string): { events: SseEvent[]; rest: string } {
  const blocks = buffer.replace(/\r\n?/g, '\n').split('\n\n')
  const rest = blocks.pop() ?? ''
  const events: SseEvent[] = []
  for (const block of blocks) {
    let event = 'message'
    const data: string[] = []
    for (const line of block.split('\n')) {
      if (line.startsWith(':')) continue
      if (line.startsWith('event:')) event = line.slice(6).trim()
      else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
    }
    if (data.length > 0) events.push({ event, data: data.join('\n') })
  }
  return { events, rest }
}

const isRecord = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v)

/** The `error` event's body (the plain endpoint's problem JSON) as the ApiError every other call throws. */
function toApiError(path: string, body: unknown): ApiError {
  const b = isRecord(body) ? body : {}
  const text = (v: unknown) => (typeof v === 'string' ? v : undefined)
  const errors = Array.isArray(b.errors)
    ? b.errors.filter(isRecord).flatMap((e) => (typeof e.field === 'string' && typeof e.message === 'string' ? [{ field: e.field, message: e.message }] : []))
    : []
  const problem: Problem = { title: text(b.title), detail: text(b.detail), code: text(b.code), errors: errors.length > 0 ? errors : undefined }
  return new ApiError(typeof b.status === 'number' ? b.status : 500, path, undefined, problem)
}

interface StreamBase {
  tenantId: string | null
  onStage: (stage: Stage) => void
  fetchFn?: typeof fetch
  signal?: AbortSignal
}

export interface StreamOptions extends StreamBase {
  conversationId: string
  body: { text: string; page?: { route: string } }
}

export interface ContinueStreamOptions extends StreamBase {
  conversationId: string
  actionId: string
  /** The id of the record the confirmed operation created, as its endpoint returned it. */
  recordId?: string
}

/**
 * `POST /api/assistant/conversations/{id}/messages/stream` with the session cookie, the CSRF token and the
 * organization, like `host.api` (EventSource cannot POST). Resolves with the conversation of the final `message`
 * event; throws the ApiError of an `error` event. Before the first event any failure is a
 * [StreamUnavailableError] (the server has not started anything, so asking again the plain way cannot store the
 * question twice); after it, the failure is final.
 */
export function streamMessage({ conversationId, body, ...rest }: StreamOptions): Promise<Conversation> {
  return streamPost({ path: `/assistant/conversations/${conversationId}/messages/stream`, body, ...rest })
}

/** The assistant going on after a confirmed card: the same events as [streamMessage], from the card's own endpoint. */
export function streamContinue({ conversationId, actionId, recordId, ...rest }: ContinueStreamOptions): Promise<Conversation> {
  return streamPost({
    path: `/assistant/conversations/${conversationId}/actions/${actionId}/continue/stream`,
    body: recordId ? { recordId } : {},
    ...rest,
  })
}

/** The shared SSE reader: any endpoint that sends `status` events and ends with one `message` or `error` (ADR 0020). */
export async function streamPost<T = Conversation>({ tenantId, path, body, onStage, fetchFn = fetch, signal }: StreamBase & { path: string; body: unknown }): Promise<T> {
  const headers = new Headers({
    Accept: 'text/event-stream, application/problem+json, application/json',
    'Content-Type': 'application/json',
  })
  if (tenantId) headers.set(TENANT_HEADER, tenantId)
  withCsrf(headers)
  let res: Response
  try {
    res = await fetchFn(`/api${path}`, { ...API_REQUEST, method: 'POST', headers, body: JSON.stringify(body), signal })
  } catch (error) {
    if (signal?.aborted) throw error
    throw new StreamUnavailableError('network', { cause: error })
  }
  // Any refusal before the stream (no session, no permission, old server): the plain endpoint reports it the usual
  // way, with the session and organization refresh that `host.api` does.
  if (!res.ok || !res.body || !/^text\/event-stream\b/i.test(res.headers.get('Content-Type') ?? '')) {
    await res.body?.cancel().catch(() => undefined)
    throw new StreamUnavailableError(`HTTP ${res.status}`)
  }

  const reader = res.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let received = false
  try {
    for (;;) {
      let chunk: ReadableStreamReadResult<Uint8Array>
      try {
        chunk = await reader.read()
      } catch (error) {
        if (signal?.aborted) throw error
        if (!received) throw new StreamUnavailableError('network', { cause: error })
        throw error
      }
      buffer += decoder.decode(chunk.value, { stream: !chunk.done })
      const parsed = parseEvents(chunk.done ? `${buffer}\n\n` : buffer)
      buffer = parsed.rest
      for (const { event, data } of parsed.events) {
        received = true
        let value: unknown
        try {
          value = JSON.parse(data)
        } catch {
          throw new Error('The message stream sent something that is not JSON')
        }
        if (event === 'status') {
          const stage = isRecord(value) ? toStage(value) : null
          if (stage) onStage(stage)
        } else if (event === 'message') {
          return value as T
        } else if (event === 'error') {
          throw toApiError(path, value)
        }
      }
      if (chunk.done) {
        if (!received) throw new StreamUnavailableError('empty stream')
        throw new Error('The message stream ended without an answer')
      }
    }
  } finally {
    void reader.cancel().catch(() => undefined)
  }
}

/**
 * Runs a streamed call and reports its progress: the stream first, the plain endpoint when the stream cannot be used
 * before its first event. `stage` is null when nothing is going on (or the stream sends no progress); `done` are the
 * texts of the tools already finished in this turn, in order: the progress shows them ticked.
 */
export function useStreamRunner() {
  const [stage, setStage] = useState<Stage | null>(null)
  const [done, setDone] = useState<readonly string[]>([])
  const active = useRef<string | null>(null)
  const mounted = useRef(true)
  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])

  const run = useCallback(async <T,>(stream: (onStage: (s: Stage) => void) => Promise<T>, fallback: () => Promise<T>): Promise<T> => {
    try {
      return await stream((s) => {
        if (!mounted.current) return
        // The tool that was running is finished as soon as the core reports anything else.
        const finished = active.current
        const next = stageLabel(s)
        active.current = next
        if (finished !== null && finished !== next) setDone((d) => [...d, finished])
        setStage(s)
      })
    } catch (error) {
      if (!(error instanceof StreamUnavailableError)) throw error
      return await fallback()
    } finally {
      active.current = null
      if (mounted.current) {
        setStage(null)
        setDone([])
      }
    }
  }, [])

  return { run, stage, done }
}

/**
 * Sends a message, or lets the assistant go on after a confirmed card, and reports progress (see [useStreamRunner]).
 */
export function useStreamedSend() {
  const { tenantId } = useHost()
  const plain = useSendMessage()
  const plainContinue = useContinueAction()
  const { run, stage, done } = useStreamRunner()

  const send = useCallback((vars: { id: string; text: string; route?: string }): Promise<Conversation> => run(
    (onStage) => streamMessage({
      tenantId,
      conversationId: vars.id,
      body: { text: vars.text, ...(vars.route ? { page: { route: vars.route } } : {}) },
      onStage,
    }),
    () => plain.mutateAsync(vars),
  ), [tenantId, plain, run])

  const continueAfter = useCallback((vars: { id: string; actionId: string; recordId?: string }): Promise<Conversation> => run(
    (onStage) => streamContinue({ tenantId, conversationId: vars.id, actionId: vars.actionId, recordId: vars.recordId, onStage }),
    () => plainContinue.mutateAsync(vars),
  ), [tenantId, plainContinue, run])

  return { send, continueAfter, stage, done }
}
