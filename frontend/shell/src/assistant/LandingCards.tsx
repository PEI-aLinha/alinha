import type { CSSProperties } from 'react'
import { cn } from '@alinha/ui'
import type { Suggestion } from './suggestions'

/** How many suggestions float around the welcome (half on each side); the others stay as chips. */
export const CARD_COUNT = 4

/** Tilt, drift period and phase of each card: different on purpose, so they never move together. */
const LOOKS = [
  { tilt: '-5deg', ms: '7s', delay: '-1s', fromX: '-30px' },
  { tilt: '4deg', ms: '8.5s', delay: '-4s', fromX: '-30px' },
  { tilt: '5deg', ms: '6.5s', delay: '-2.5s', fromX: '30px' },
  { tilt: '-4deg', ms: '9s', delay: '-6s', fromX: '30px' },
] as const

/** Width of the centred column (COLUMN in ChatThread) and of a card: the gutters beside it are what is left. */
export const CARD_WIDTH = 188
export const GUTTER_MIN = '@[1150px]'

export const cardsOf = (suggestions: readonly Suggestion[]): readonly Suggestion[] =>
  suggestions.filter((s) => s.short && !s.policy).slice(0, CARD_COUNT)

/**
 * Gemini-style floating cards on both sides of the welcome. They are the first suggestions again (same prompt, same
 * handler), so on wide containers they replace those chips. Hidden below 1150px of thread width (the gutters beside the 720px column must hold a 188px card), where the chips stay.
 */
export function LandingCards({ suggestions, disabledFor, onPick }: {
  suggestions: readonly Suggestion[]
  disabledFor: (s: Suggestion) => boolean
  onPick: (s: Suggestion) => void
}) {
  const column = (from: number, side: 'left' | 'right') => (
    <li key={side} className={cn('absolute inset-y-0 flex w-[calc((100%-720px)/2)] list-none items-center justify-center', side === 'left' ? 'left-0' : 'right-0')}>
      <ul className="m-0 flex list-none flex-col gap-6 p-0">
        {suggestions.slice(from, from + 2).map((s, j) => {
          const i = from + j
          const look = LOOKS[i]
          const Icon = s.icon
          return (
            <li key={s.label} style={{ '--i': i, '--from-x': look.fromX } as CSSProperties} className="float-slot w-[188px]">
              <div style={{ '--float-ms': look.ms, '--float-delay': look.delay } as CSSProperties} className="float-card">
                <button type="button" disabled={disabledFor(s)} onClick={() => onPick(s)} style={{ '--tilt': look.tilt } as CSSProperties}
                  className="tilt-card pointer-events-auto flex w-full flex-col items-start gap-2.5 rounded-[18px] border border-line-soft bg-paper p-3.5 text-left shadow-[0_14px_34px_rgb(var(--shadow-rgb)/0.12)] hover:shadow-[0_20px_44px_rgb(var(--shadow-rgb)/0.18)] focus-visible:outline-2 focus-visible:outline-signal disabled:opacity-50">
                  <span aria-hidden className="tilt-icon grid size-9 place-items-center rounded-[11px] text-brand-deep">
                    <Icon className="size-[19px]" />
                  </span>
                  <span className="text-[0.9375rem] font-extrabold leading-tight text-ink">{s.short}</span>
                  {s.label !== s.short && <span className="text-[0.75rem] leading-snug text-muted">{s.label}</span>}
                </button>
              </div>
            </li>
          )
        })}
      </ul>
    </li>
  )
  return (
    <ul aria-label="Sugestões" data-testid="landing-cards" className="pointer-events-none absolute inset-0 m-0 hidden list-none p-0 @[1150px]:block">
      {column(0, 'left')}
      {suggestions.length > 2 && column(2, 'right')}
    </ul>
  )
}
