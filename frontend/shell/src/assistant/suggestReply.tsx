import { useState } from 'react'
import { useMutation } from '@tanstack/react-query'
import { Sparkles } from 'lucide-react'
import { ApiError, errorMessage, isAiUnavailable, useHost } from '@alinha/plugin-sdk'
import { AIBadge, Button, useToast } from '@alinha/ui'

/** POST /api/assistant/conversations/{id}/suggest-reply: a draft for the consultant to edit. Local type, as `briefing.ts`. */
export interface SuggestedReply {
  text: string
  aiGenerated: true
}

export const suggestReplyPath = (conversationId: string) => `/assistant/conversations/${conversationId}/suggest-reply`

const UNAVAILABLE = 'O assistente não está disponível neste momento. Pode escrever a resposta à mão.'

export function useSuggestReply() {
  const { api } = useHost()
  return useMutation<SuggestedReply, Error, string>({
    mutationFn: (conversationId) => api<SuggestedReply>(suggestReplyPath(conversationId), { method: 'POST' }),
  })
}

/**
 * «Sugerir resposta»: asks for a draft and hands it to `onDraft`, which puts it in the reply box. It never sends
 * anything: the consultant reads, edits and sends (AI drafts, humans decide).
 */
export function SuggestReply({ conversationId, onDraft }: { conversationId: string; onDraft: (text: string) => void }) {
  const suggest = useSuggestReply()
  const toast = useToast()
  const [drafted, setDrafted] = useState(false)

  const run = () => suggest.mutate(conversationId, {
    onSuccess: ({ text }) => { onDraft(text); setDrafted(true) },
    onError: (error) => toast.show(
      isAiUnavailable(error) || (error instanceof ApiError && error.status === 503) ? UNAVAILABLE : errorMessage(error),
      'error',
    ),
  })

  return (
    <div className="flex flex-col items-start gap-1.5">
      <Button type="button" size="sm" variant="secondary" disabled={suggest.isPending} onClick={run}
        icon={<Sparkles className="size-4" aria-hidden />}>
        {suggest.isPending ? 'A preparar o rascunho…' : 'Sugerir resposta'}
      </Button>
      {drafted && (
        <p role="status" className="flex flex-wrap items-center gap-1.5 text-[0.75rem] text-ink-soft">
          <AIBadge kind="proposal" />
          Rascunho gerado por IA: reveja e edite antes de enviar.
        </p>
      )}
    </div>
  )
}
