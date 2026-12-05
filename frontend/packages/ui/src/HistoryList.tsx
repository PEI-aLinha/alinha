import type { ReactNode } from 'react'
import { Bot, Sparkles } from 'lucide-react'
import { Avatar, initialsOf } from './Brand'
import { Badge } from './Badge'

/** `person`: someone named; `system`: a job or an automatic step; `ai`: the platform's AI. */
export type HistoryActorKind = 'person' | 'system' | 'ai'

export interface HistoryItem {
  id: string
  /** Who did it: a person's name (already resolved, never an id) or the label of the system or AI. */
  actor: { name: string; kind: HistoryActorKind }
  /** What was done, as a sentence of its own ("Alterou um risco", "A avaliação foi analisada"). */
  summary: ReactNode
  /** More about it, under the summary ("Nível: Médio → Alto"). */
  details?: ReactNode
  /** When, as ISO 8601: goes to `<time dateTime>`. */
  at: string
  /** When, as the page shows it (e.g. "5 dez 2026, 14:03"): the list does not format dates. */
  when: string
  /** Where it happened or on what, after the date ("Registo de riscos"). */
  context?: ReactNode
  /** The change carries content written by AI (AI Act): shown with a label. */
  aiGenerated?: boolean
}

export interface HistoryListProps {
  items: readonly HistoryItem[]
  /** Accessible name of the list. */
  label?: string
  empty?: ReactNode
}

const MARKER = 'relative z-10 grid size-7 shrink-0 place-items-center rounded-full ring-4 ring-paper'

function Marker({ actor }: { actor: HistoryItem['actor'] }) {
  if (actor.kind === 'person') {
    return <span className="relative z-10 shrink-0 rounded-full ring-4 ring-paper"><Avatar initials={initialsOf(actor.name)} size={28} /></span>
  }
  const Icon = actor.kind === 'ai' ? Sparkles : Bot
  return <span className={`${MARKER} bg-brand-deep text-signal-soft`}><Icon className="size-3.5" aria-hidden /></span>
}

/**
 * A change history as a timeline (FR29): who, what and when, newest first as given. The page resolves names and
 * formats dates; the list only lays them out.
 */
export function HistoryList({ items, label = 'Histórico de alterações', empty = 'Ainda não há alterações registadas.' }: HistoryListProps) {
  if (items.length === 0) return <p className="text-[0.8125rem] text-muted">{empty}</p>
  return (
    <ol aria-label={label} className="relative flex flex-col gap-4 before:absolute before:bottom-2 before:left-[13px] before:top-2 before:w-px before:bg-line-soft">
      {items.map((item) => (
        <li key={item.id} className="relative flex gap-3">
          <Marker actor={item.actor} />
          <div className="min-w-0 flex-1 pt-0.5">
            <p className="text-[0.9375rem] font-semibold leading-snug text-ink">{item.summary}</p>
            {item.details && <p className="mt-0.5 text-[0.8125rem] text-ink-soft">{item.details}</p>}
            <p className="mt-1 flex flex-wrap items-center gap-x-1.5 gap-y-1 text-[0.75rem] text-muted">
              <span className="font-bold text-ink-soft">{item.actor.name}</span>
              <span aria-hidden>·</span>
              <time dateTime={item.at}>{item.when}</time>
              {item.context && <><span aria-hidden>·</span>{item.context}</>}
              {item.aiGenerated && <Badge tone="outline" icon={<span aria-hidden>✦</span>}>Gerado por IA</Badge>}
            </p>
          </div>
        </li>
      ))}
    </ol>
  )
}
