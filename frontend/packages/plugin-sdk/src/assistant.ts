import { useCallback } from 'react'
import { errorMessage } from './errors'
import { useHost } from './index'

/** A reply from the assistant, shaped for a page that shows it once (`InlineAi`). */
export interface AssistantReply {
  text: string
  /** Legislation excerpts and the organization data the reply used, as one list of plain labels. */
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  consultantEmail: string | null
}

interface ConversationMessage {
  role: string
  text: string
  sources: string[]
  organizationSources: Array<{ id: string; label: string }>
  notAnswered: boolean
  heldForReview: boolean
  createdAt: string
}

interface Conversation { id: string; messages: ConversationMessage[] }

/**
 * Asks the assistant (the agent with the platform's read tools, ADR 0023) one question written by the page, the way a
 * page puts AI where the work is, e.g. with `InlineAi`: a conversation is opened, asked once, read and deleted, so these
 * one-off answers never pile up in the person's assistant history. The audit trail still records the AI call. The error
 * it throws carries the backend's own message in Portuguese (`errorMessage`). The caller checks
 * `can('conversation', 'write')`.
 *
 * A reply the assistant held back (a notice, or kept for the consultant's review) or could not answer comes back as
 * `notAnswered`: the page never shows it as an answer.
 */
export function useAskAssistant(): (question: string) => Promise<AssistantReply> {
  const { api } = useHost()
  return useCallback(async (question: string) => {
    let id: string | null = null
    try {
      const created = await api<Conversation>('/assistant/conversations', { method: 'POST' })
      id = created.id
      const conversation = await api<Conversation>(`/assistant/conversations/${encodeURIComponent(id)}/messages`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text: question }),
      })
      return toReply(conversation)
    } catch (error) {
      throw new Error(errorMessage(error), { cause: error })
    } finally {
      // Best effort: a conversation left behind is only history, and must never hide the answer or its error.
      if (id) await api(`/assistant/conversations/${encodeURIComponent(id)}`, { method: 'DELETE' }).catch(() => undefined)
    }
  }, [api])
}

/** The `[org:<section>]` marks of the organization's own data: the sources list them already (as the chat does). */
const ORG_CITATION = /[ \t]*\[org:[a-z0-9_-]+(?:\s*;\s*org:[a-z0-9_-]+)*\]/gi

/** The citation marks the sources list already shows: `[org:...]` ones, and `[<source>]` for each listed source. */
function withoutCitations(text: string, sources: readonly string[]): string {
  return sources.reduce((acc, source) => acc.split(` [${source}]`).join('').split(`[${source}]`).join(''), text.replace(ORG_CITATION, ''))
}

function toReply(conversation: Conversation): AssistantReply {
  const last = [...conversation.messages].reverse().find((m) => m.role !== 'user')
  const usable = last !== undefined && last.role === 'assistant' && !last.heldForReview && !last.notAnswered
  return {
    text: usable ? withoutCitations(last.text, last.sources) : '',
    sources: usable ? [...last.sources, ...last.organizationSources.map((s) => `Dados da organização: ${s.label}`)] : [],
    notAnswered: !usable,
    aiGenerated: true,
    generatedAt: last?.createdAt ?? new Date().toISOString(),
    consultantEmail: null,
  }
}
