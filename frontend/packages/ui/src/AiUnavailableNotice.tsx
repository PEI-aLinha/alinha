import { CloudOff, Hourglass } from 'lucide-react'
import { Button } from './Button'
import { cn } from './cn'

type AiNoticeState = 'unavailable' | 'pending'

const TEXT: Record<AiNoticeState, { title: string; body: string }> = {
  unavailable: {
    title: 'Sugestões de IA indisponíveis',
    body: 'Neste momento não conseguimos obter sugestões automáticas. Pode continuar: o que vê nesta página não depende delas. Tente mais tarde.',
  },
  pending: {
    title: 'Sugestões de IA em preparação',
    body: 'As sugestões automáticas ainda não estão prontas. Pode continuar a trabalhar: aparecem aqui quando estiverem.',
  },
}

/**
 * Says that AI suggestions are missing, without stopping the page (#35). Show it next to the deterministic result
 * (e.g. the Compliance Engine's order) when `isAiUnavailable(error)` from `@alinha/plugin-sdk` is true, or with
 * `state="pending"` while a queued draft is not ready. Unavailable is an alert, like the other failure messages; pending
 * is a polite status.
 */
export function AiUnavailableNotice({
  state = 'unavailable',
  onRetry,
  className,
}: {
  state?: AiNoticeState
  onRetry?: () => void
  className?: string
}) {
  const { title, body } = TEXT[state]
  const Icon = state === 'pending' ? Hourglass : CloudOff
  return (
    <div role={state === 'unavailable' ? 'alert' : 'status'} className={cn('flex items-start gap-3 rounded-[10px] border border-line bg-paper-soft px-4 py-3 text-sm', className)}>
      <Icon className="mt-[2px] size-4 shrink-0 text-ink-soft" aria-hidden />
      <div className="flex min-w-0 flex-col gap-1">
        <p className="font-semibold">{title}</p>
        <p className="text-ink-soft">{body}</p>
        {onRetry && state === 'unavailable' && (
          <div className="mt-1">
            <Button variant="secondary" size="sm" onClick={onRetry}>Tentar de novo</Button>
          </div>
        )}
      </div>
    </div>
  )
}
