import { useCallback, useMemo } from 'react'
import { useNavigate, useSearchParams } from 'react-router'
import { errorMessage } from './errors'
import { ApiError, useHost, type PluginHost } from './index'
import { withTenant } from './tenant'

/** A reply from the assistant, shaped for a page that shows it once (`InlineAi`). */
export interface AssistantReply {
  text: string
  /** Legislation excerpts and the organization data the reply used, as one list of plain labels. */
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  /** The conversation that holds the exchange: ask again in it, take it to the chat, or discard it. */
  conversationId: string
}

interface ConversationMessage {
  role: string
  text: string
  /** Legislation excerpts as text; the portfolio's messages list objects (`{ id, kind, label }`) instead. */
  sources: Array<string | { label: string }>
  /** The portfolio's messages carry none. */
  organizationSources?: Array<{ id: string; label: string }>
  notAnswered: boolean
  heldForReview: boolean
  createdAt: string
}

interface Conversation { id: string; messages: ConversationMessage[] }

/** What a page may ask the assistant: a first question, or a follow-up in the conversation the first one opened. */
export type AskAssistant = (question: string, conversationId?: string) => Promise<AssistantReply>

/**
 * Whose assistant: one organization's (`/assistant/conversations`, tenant from the area) or the consultant's across
 * their portfolio (`/assistant/portfolio/conversations`, ADR 0028), which names the client of every fact it gives.
 */
export type AssistantScope = 'organization' | 'portfolio'

const BASE: Record<AssistantScope, string> = { organization: '/assistant/conversations', portfolio: '/assistant/portfolio/conversations' }
const conversationPath = (scope: AssistantScope, id: string) => `${BASE[scope]}/${encodeURIComponent(id)}`

const NOT_IN_PORTFOLIO = 'Esta organização não faz parte da sua carteira.'

/**
 * `host.api` for one client's conversation: with a `tenantId`, every call carries that organization in
 * `X-Alinha-Tenant` (the organization assistant of that client, whose tools read only its data), instead of the
 * portfolio's none. The id must be one of the session's own `organizations`: anything else fails before a request
 * is made, so an id from text, a URL or a response can never pick the tenant. Without `tenantId` it is `host.api`.
 */
function useConversationApi(tenantId: string | undefined): PluginHost['api'] {
  const { api, organizations } = useHost()
  return useMemo(() => {
    if (tenantId === undefined) return api
    const allowed = organizations?.some((o) => o.id === tenantId) ?? false
    return (<T,>(path: string, init: RequestInit = {}) =>
      allowed
        ? api<T>(path, withTenant(init, tenantId))
        : Promise.reject(new ApiError(403, path, undefined, { code: 'TENANT_FORBIDDEN', detail: NOT_IN_PORTFOLIO }))) as PluginHost['api']
  }, [api, organizations, tenantId])
}

/**
 * Asks the assistant (the agent with the platform's read tools, ADR 0023) a question written by the page, the way a
 * page puts AI where the work is, e.g. with `InlineAi`. The first question opens a conversation; a follow-up passes its
 * `conversationId` and continues it, so the person can answer the AI without leaving the page. The conversation is kept
 * until the page calls `useDiscardConversation` (the person closed the answer) or the person takes it to the chat
 * (`useContinueInChat`), so one-off answers never pile up in the assistant history. The audit trail records every AI
 * call. The error it throws carries the backend's own message in Portuguese (`errorMessage`). The caller checks
 * `can('conversation', 'write')`.
 *
 * A reply the assistant held back (a notice, or kept for the consultant's review) or could not answer comes back as
 * `notAnswered`: the page never shows it as an answer.
 *
 * `tenantId` asks in one client's own conversation from a page that has no active organization (the consultant's
 * portfolio): it is the `id` of one of `useHost().organizations`, with the `organization` scope.
 */
export function useAskAssistant(scope: AssistantScope = 'organization', tenantId?: string): AskAssistant {
  const api = useConversationApi(tenantId)
  return useCallback(async (question: string, conversationId?: string) => {
    let created: string | null = null
    try {
      if (!conversationId) {
        created = (await api<Conversation>(BASE[scope], { method: 'POST' })).id
      }
      const id = conversationId ?? created!
      const conversation = await api<Conversation>(`${conversationPath(scope, id)}/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text: question }),
      })
      created = null
      return toReply(conversation)
    } catch (error) {
      // A conversation this call opened and could not use is only history: best effort, never hiding the error.
      if (created) await api(conversationPath(scope, created), { method: 'DELETE' }).catch(() => undefined)
      throw new Error(errorMessage(error), { cause: error })
    }
  }, [api, scope])
}

/** Deletes a conversation `useAskAssistant` opened, when its answer is closed. Best effort: it never throws. */
export function useDiscardConversation(scope: AssistantScope = 'organization', tenantId?: string): (conversationId: string) => Promise<void> {
  const api = useConversationApi(tenantId)
  return useCallback(async (conversationId: string) => {
    await api(conversationPath(scope, conversationId), { method: 'DELETE' }).catch(() => undefined)
  }, [api, scope])
}

/**
 * Opens the assistant's chat on a conversation: an organization's on the page the person is on (`?chat=<id>`, the same
 * link notifications use), the portfolio's on its own page (`/portfolio/assistant/<id>`, which is a page, not a panel).
 */
export function useContinueInChat(scope: AssistantScope = 'organization'): (conversationId: string) => void {
  const [, setParams] = useSearchParams()
  const navigate = useNavigate()
  return useCallback((conversationId: string) => {
    if (scope === 'portfolio') {
      navigate(`/portfolio/assistant/${encodeURIComponent(conversationId)}`)
      return
    }
    setParams((current) => {
      const next = new URLSearchParams(current)
      next.set('chat', conversationId)
      return next
    })
  }, [setParams, navigate, scope])
}

/**
 * The three handlers `InlineAi` takes, wired to the assistant: ask (and follow up), take it to the chat, discard.
 * With `tenantId` (one client, from the portfolio) there is no «Continuar no chat»: the chat opens on the client's own
 * pages, so `onContinue` is left out and the answer stays ephemeral.
 */
export function useInlineAssistant(scope: AssistantScope = 'organization', tenantId?: string) {
  const onAsk = useAskAssistant(scope, tenantId)
  const onDiscard = useDiscardConversation(scope, tenantId)
  const onContinue = useContinueInChat(scope)
  return tenantId === undefined ? { onAsk, onContinue, onDiscard } : { onAsk, onDiscard }
}

/** The `[org:<section>]` marks of the organization's own data: the sources list them already (as the chat does). */
const ORG_CITATION = /[ \t]*\[org:[a-z0-9_-]+(?:\s*;\s*org:[a-z0-9_-]+)*\]/gi

/** The citation marks the sources list already shows: `[org:...]` ones, and `[<source>]` for each listed source. */
function withoutCitations(text: string, sources: readonly string[]): string {
  return sources.reduce((acc, source) => acc.split(` [${source}]`).join('').split(`[${source}]`).join(''), text.replace(ORG_CITATION, ''))
}

const sourceLabel = (source: string | { label: string }) => (typeof source === 'string' ? source : source.label)

function toReply(conversation: Conversation): AssistantReply {
  const last = [...conversation.messages].reverse().find((m) => m.role !== 'user')
  const usable = last !== undefined && last.role === 'assistant' && !last.heldForReview && !last.notAnswered
  const labels = usable ? last.sources.map(sourceLabel) : []
  return {
    text: usable ? withoutCitations(last.text, labels) : '',
    sources: usable ? [...labels, ...(last.organizationSources ?? []).map((s) => `Dados da organização: ${s.label}`)] : [],
    notAnswered: !usable,
    aiGenerated: true,
    generatedAt: last?.createdAt ?? new Date().toISOString(),
    conversationId: conversation.id,
  }
}
