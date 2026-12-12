import { useMemo, useState, type ReactNode } from 'react'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import { Badge } from './Badge'
import { cn } from './cn'

export type CalendarTone = 'overdue' | 'soon' | 'later'

export interface CalendarEntry {
  id: string
  /** `yyyy-MM-dd` */
  date: string
  title: string
  /** What it is and where it comes from, as one short line (e.g. "Tarefa · Avaliação"). */
  detail?: string
  tone: CalendarTone
  /** Where the entry takes the person: rendered by the host, so the calendar knows no routes. */
  action?: ReactNode
}

const WEEKDAYS = ['seg', 'ter', 'qua', 'qui', 'sex', 'sáb', 'dom'] as const
const CHIPS_PER_DAY = 2
const TONE_LABEL: Record<CalendarTone, string> = { overdue: 'em atraso', soon: 'em breve', later: '' }

const iso = (year: number, month: number, day: number) => new Date(Date.UTC(year, month, day)).toISOString().slice(0, 10)
const monthName = (year: number, month: number) =>
  new Intl.DateTimeFormat('pt-PT', { month: 'long', year: 'numeric', timeZone: 'UTC' }).format(new Date(Date.UTC(year, month, 1)))
const dayName = (date: string) =>
  new Intl.DateTimeFormat('pt-PT', { weekday: 'long', day: 'numeric', month: 'long', timeZone: 'UTC' }).format(new Date(`${date}T00:00:00Z`))

/** The days of a month as whole weeks, Monday first; the days of the neighbouring months only fill the rows. */
function weeksOf(year: number, month: number): string[][] {
  const first = new Date(Date.UTC(year, month, 1))
  const lead = (first.getUTCDay() + 6) % 7
  const total = Math.ceil((lead + new Date(Date.UTC(year, month + 1, 0)).getUTCDate()) / 7) * 7
  const days = Array.from({ length: total }, (_, i) => iso(year, month, 1 - lead + i))
  return Array.from({ length: total / 7 }, (_, w) => days.slice(w * 7, w * 7 + 7))
}

const chipClass: Record<CalendarTone, string> = {
  overdue: 'bg-brand-deep text-white',
  soon: 'border border-brand bg-brand-soft text-brand-deep',
  later: 'bg-paper-soft text-ink',
}

/**
 * A month on a grid, Monday first, with what has a date on each day and the day's list underneath when one is chosen.
 * It only shows dates the host gives it and sets none. Late and soon are said in words in the day's list and in each
 * day's label, never by colour alone. Presentational: the entries come from the page.
 */
export function MonthCalendar({ entries, today, className }: { entries: readonly CalendarEntry[]; today: string; className?: string }) {
  const [year0, month0] = today.split('-').map(Number) as [number, number]
  const [shown, setShown] = useState({ year: year0, month: month0 - 1 })
  const [selected, setSelected] = useState<string | null>(null)
  const weeks = useMemo(() => weeksOf(shown.year, shown.month), [shown])
  const byDate = useMemo(() => {
    const map = new Map<string, CalendarEntry[]>()
    for (const entry of entries) map.set(entry.date, [...(map.get(entry.date) ?? []), entry])
    return map
  }, [entries])

  const go = (delta: number) => {
    const next = new Date(Date.UTC(shown.year, shown.month + delta, 1))
    setShown({ year: next.getUTCFullYear(), month: next.getUTCMonth() })
    setSelected(null)
  }
  const atToday = shown.year === year0 && shown.month === month0 - 1
  const chosen = selected ? byDate.get(selected) ?? [] : []

  return (
    <section aria-label="Calendário" className={cn('flex flex-col gap-4', className)}>
      <header className="flex flex-wrap items-center gap-2">
        <h2 className="section-title mr-auto first-letter:uppercase" aria-live="polite">{monthName(shown.year, shown.month)}</h2>
        {!atToday && (
          <button type="button" className="rounded-[10px] px-3 py-1.5 text-[0.8125rem] font-semibold text-brand hover:bg-paper-soft"
            onClick={() => { setShown({ year: year0, month: month0 - 1 }); setSelected(null) }}>Hoje</button>
        )}
        <button type="button" aria-label="Mês anterior" onClick={() => go(-1)} className="grid size-9 place-items-center rounded-[10px] border border-line-soft hover:bg-paper-soft">
          <ChevronLeft className="size-4" aria-hidden />
        </button>
        <button type="button" aria-label="Mês seguinte" onClick={() => go(1)} className="grid size-9 place-items-center rounded-[10px] border border-line-soft hover:bg-paper-soft">
          <ChevronRight className="size-4" aria-hidden />
        </button>
      </header>

      <div role="grid" aria-label={monthName(shown.year, shown.month)} className="overflow-hidden rounded-[14px] border border-line-soft bg-paper">
        <div role="row" className="grid grid-cols-7 border-b border-line-soft bg-paper-soft">
          {WEEKDAYS.map((d) => <div key={d} role="columnheader" className="px-2 py-1.5 text-center text-[0.75rem] font-semibold uppercase tracking-wide text-ink-soft">{d}</div>)}
        </div>
        {weeks.map((week) => (
          <div key={week[0]} role="row" className="grid grid-cols-7 border-b border-line-soft last:border-b-0">
            {week.map((date) => (
              <Day key={date} date={date} inMonth={date.slice(0, 7) === iso(shown.year, shown.month, 1).slice(0, 7)} today={today}
                entries={byDate.get(date) ?? []} selected={selected === date} onSelect={() => setSelected(selected === date ? null : date)} />
            ))}
          </div>
        ))}
      </div>

      {selected && (
        <section aria-label={`Dia ${dayName(selected)}`} className="rounded-[14px] border border-line-soft bg-paper p-4">
          <h3 className="mb-2 text-[0.9375rem] font-bold first-letter:uppercase">{dayName(selected)}</h3>
          {chosen.length === 0
            ? <p className="text-[0.8125rem] text-ink-soft">Nada com data neste dia.</p>
            : (
              <ul className="divide-y divide-line-soft">
                {chosen.map((entry) => (
                  <li key={entry.id} className="flex flex-wrap items-center justify-between gap-3 py-2.5">
                    <div className="min-w-0 flex-1">
                      <p className="text-[0.9375rem] font-semibold">{entry.title}</p>
                      {entry.detail && <p className="text-[0.8125rem] text-ink-soft">{entry.detail}</p>}
                    </div>
                    {entry.tone === 'overdue' && <Badge tone="dark">Em atraso</Badge>}
                    {entry.tone === 'soon' && <Badge tone="outline">Em breve</Badge>}
                    {entry.action}
                  </li>
                ))}
              </ul>
            )}
        </section>
      )}
    </section>
  )
}

function Day({ date, inMonth, today, entries, selected, onSelect }: {
  date: string
  inMonth: boolean
  today: string
  entries: readonly CalendarEntry[]
  selected: boolean
  onSelect: () => void
}) {
  const number = Number(date.slice(8))
  const isToday = date === today
  const late = entries.filter((e) => e.tone === 'overdue').length
  const label = `${dayName(date)}${isToday ? ', hoje' : ''}: ${entries.length === 0 ? 'nada com data' : `${entries.length} ${entries.length === 1 ? 'item' : 'itens'}${late ? `, ${late} ${TONE_LABEL.overdue}` : ''}`}`
  const extra = entries.length - CHIPS_PER_DAY
  return (
    <div role="gridcell" className={cn('border-r border-line-soft last:border-r-0', !inMonth && 'bg-paper-soft/60 text-muted', selected && 'bg-brand-soft/40')}>
      <button type="button" aria-label={label} aria-pressed={selected} onClick={onSelect}
        className="flex min-h-[5.5rem] w-full flex-col items-stretch gap-1 p-1.5 text-left hover:bg-paper-soft focus-visible:relative focus-visible:outline-2 focus-visible:outline-brand max-sm:min-h-[3.25rem]">
        <span className={cn('grid size-6 place-items-center self-start rounded-full text-[0.8125rem] font-semibold', isToday && 'bg-brand text-white')}>{number}</span>
        <span className="flex flex-col gap-0.5 max-sm:hidden">
          {entries.slice(0, CHIPS_PER_DAY).map((e) => (
            <span key={e.id} className={cn('truncate rounded-[6px] px-1.5 py-0.5 text-[0.6875rem] font-semibold', chipClass[e.tone])}>{e.title}</span>
          ))}
          {extra > 0 && <span className="px-1 text-[0.6875rem] font-semibold text-ink-soft">+{extra}</span>}
        </span>
        {entries.length > 0 && (
          <span aria-hidden className={cn('hidden size-2 rounded-full max-sm:block', late ? 'bg-brand-deep' : 'bg-brand')} />
        )}
      </button>
    </div>
  )
}
