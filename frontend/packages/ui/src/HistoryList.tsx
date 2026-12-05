import { Bot, Sparkles } from 'lucide-react'
import { Avatar } from './Brand'

export interface HistoryItem {
  id: string
  /** The person, for `actorType` «user». */
  who: { name: string; initials: string } | null
  actorType: 'user' | 'system' | 'ai'
  /** What changed, starting with a capital letter («Alterou a morada»); it is shown after the actor's name. */
  summary: string
  /** ISO 8601. */
  createdAt: string
  context?: string
}

const DATE_TIME = new Intl.DateTimeFormat('pt-PT', { dateStyle: 'short', timeStyle: 'short' })

/** Change history as a timeline: who, when, what. */
export function HistoryList({ items }: { items: readonly HistoryItem[] }) {
  if (items.length === 0) return <p className="text-[0.8125rem] text-muted">Ainda não há alterações registadas.</p>
  return (
    <ol className="relative flex flex-col gap-4 before:absolute before:bottom-2 before:left-[13px] before:top-2 before:w-px before:bg-line-soft">
      {items.map((h) => (
        <li key={h.id} className="relative flex gap-3">
          {h.actorType === 'user' && h.who ? (
            <span className="relative z-10 rounded-full ring-4 ring-paper"><Avatar initials={h.who.initials} size={28} /></span>
          ) : (
            <span className="relative z-10 grid size-7 place-items-center rounded-full bg-brand-deep text-signal-soft ring-4 ring-paper">
              {h.actorType === 'ai' ? <Sparkles className="size-3.5" aria-hidden /> : <Bot className="size-3.5" aria-hidden />}
            </span>
          )}
          <div className="min-w-0 flex-1 pt-0.5">
            <p className="text-[0.8125rem]">
              <span className="font-bold">{h.actorType === 'ai' ? 'IA do aLinha' : h.actorType === 'system' ? 'Sistema' : (h.who?.name ?? 'Utilizador')}</span>{' '}
              <span className="text-ink-soft">{h.summary.charAt(0).toLowerCase() + h.summary.slice(1)}</span>
            </p>
            <p className="mt-0.5 text-[0.75rem] text-muted">
              <time dateTime={h.createdAt}>{DATE_TIME.format(new Date(h.createdAt))}</time>
              {h.context && <> · {h.context}</>}
            </p>
          </div>
        </li>
      ))}
    </ol>
  )
}
