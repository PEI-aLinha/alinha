import { useState } from 'react'
import { ThumbsDown, ThumbsUp } from 'lucide-react'
import { errorMessage } from '@alinha/plugin-sdk'
import { cn } from '@alinha/ui'
import { useRateMessage, type Conversation, type FeedbackReason, type Message } from './api'

export const REASONS: readonly { value: FeedbackReason; label: string }[] = [
  { value: 'wrong', label: 'Está errado' },
  { value: 'incomplete', label: 'Está incompleto' },
  { value: 'not_useful', label: 'Não ajuda' },
  { value: 'unclear', label: 'Não percebi' },
  { value: 'other', label: 'Outro motivo' },
]

const BTN = 'grid size-8 place-items-center rounded-[8px] text-muted hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-signal aria-pressed:bg-brand-soft aria-pressed:text-brand'

// Unrated, the thumbs wait for hover or keyboard focus on the reply, and take no height: under the bubble, over the
// gap to the next message (beside the bubble on the page, on a wide screen). Where nothing can hover they always show.
const RESTING = [
  'opacity-0 group-focus-within/reply:opacity-100 group-hover/reply:opacity-100 [@media(hover:none)]:opacity-100',
  '[@media(hover:hover)]:absolute [@media(hover:hover)]:left-0 [@media(hover:hover)]:top-full [@media(hover:hover)]:[&_button]:size-6',
  'md:[@media(hover:hover)]:group-data-[layout=page]/thread:bottom-0 md:[@media(hover:hover)]:group-data-[layout=page]/thread:left-full',
  'md:[@media(hover:hover)]:group-data-[layout=page]/thread:top-auto md:[@media(hover:hover)]:group-data-[layout=page]/thread:ml-1',
].join(' ')

/** Thumbs of an assistant reply of the person's own conversation; «não gostei» offers a reason (optional). */
export function Feedback({ conversation, message }: { conversation: Conversation; message: Message }) {
  const rate = useRateMessage()
  const [choosing, setChoosing] = useState(false)
  const current = message.feedback ?? null

  const send = (rating: 'up' | 'down', reason?: FeedbackReason) =>
    rate.mutate({ conversationId: conversation.id, messageId: message.id, rating: { rating, ...(reason ? { reason } : {}) } })

  return (
    <div className={cn('flex flex-col gap-1.5', !current && !choosing && !rate.isError && RESTING)}>
      <div role="group" aria-label="Avaliar esta resposta" className="flex items-center gap-1">
        <button type="button" aria-label="Resposta útil" aria-pressed={current?.rating === 'up'} disabled={rate.isPending}
          onClick={() => { setChoosing(false); send('up') }} className={BTN}>
          <ThumbsUp className="size-4" aria-hidden />
        </button>
        <button type="button" aria-label="Resposta pouco útil" aria-pressed={current?.rating === 'down'} disabled={rate.isPending}
          onClick={() => { setChoosing(true); send('down') }} className={BTN}>
          <ThumbsDown className="size-4" aria-hidden />
        </button>
        {current && !choosing && <span role="status" className="text-[0.75rem] text-muted">Obrigado pela opinião.</span>}
      </div>
      {choosing && (
        <div role="group" aria-label="O que correu mal?" className="flex flex-wrap gap-1.5">
          {REASONS.map((r) => (
            <button key={r.value} type="button" disabled={rate.isPending} onClick={() => { send('down', r.value); setChoosing(false) }}
              className="rounded-[16px] border border-brand-soft bg-paper px-2.5 py-1 text-[0.75rem] font-bold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
              {r.label}
            </button>
          ))}
        </div>
      )}
      {current?.rating === 'down' && current.reason && !choosing && (
        <span className="text-[0.75rem] text-muted">Motivo: {REASONS.find((r) => r.value === current.reason)?.label}</span>
      )}
      {rate.isError && <span role="alert" className="text-[0.75rem] font-semibold text-danger">{errorMessage(rate.error)}</span>}
    </div>
  )
}
