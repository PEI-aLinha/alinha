import { useCallback } from 'react'
import { errorMessage } from './errors'
import { useHost } from './index'

/** What `POST /api/ai/assistant/ask` answers (`AssistantAnswer` in contracts/openapi/alinha.yaml). */
export interface AssistantReply {
  text: string
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  consultantEmail: string | null
}

/**
 * Asks the assistant one question for the page the person is on (`POST /api/ai/assistant/ask`, with the tenant of the
 * session): the way a page puts AI where the work is, e.g. with `InlineAi`. The error it throws carries the backend's
 * own message in Portuguese (`errorMessage`), not the technical one. The caller checks `can('assistant', 'ask')`.
 */
export function useAskAssistant(): (question: string) => Promise<AssistantReply> {
  const { api } = useHost()
  return useCallback(async (question: string) => {
    try {
      return await api<AssistantReply>('/ai/assistant/ask', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ question }),
      })
    } catch (error) {
      throw new Error(errorMessage(error), { cause: error })
    }
  }, [api])
}
