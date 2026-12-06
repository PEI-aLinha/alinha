import { Check } from 'lucide-react'
import { cn } from './cn'

export interface PanelStepsProps {
  labels: readonly string[]
  /** Index of the current step (0-based). Earlier steps are done. */
  current: number
  /** Names the list for screen readers ("Passos do registo"). */
  label: string
  /** Words read after each step by screen readers; European Portuguese unless a translated page passes its own. */
  status?: { done: string; current: string; todo: string }
}

const PT_STATUS = { done: 'concluído', current: 'passo atual', todo: 'por fazer' }

/**
 * The registration steps on the dark brand panel: vertical and white (prototype Stepper, orientation "vertical").
 * The Keycloak theme and the app's onboarding layout both use it, so the flow reads as one: same names, same count.
 * On light backgrounds use `Stepper`.
 */
export function PanelSteps({ labels, current, label, status = PT_STATUS }: PanelStepsProps) {
  return (
    <ol aria-label={label} className="flex flex-col gap-4">
      {labels.map((text, i) => {
        const done = i < current
        const active = i === current
        return (
          <li key={text} aria-current={active ? 'step' : undefined} className="flex items-center gap-3">
            <span aria-hidden className={cn('grid size-7 shrink-0 place-items-center rounded-full text-[0.8125rem] font-bold',
              done ? 'bg-white/90 text-brand' : active ? 'bg-signal text-white' : 'border border-white/50 text-white/75')}>
              {done ? <Check className="size-3.5" strokeWidth={3} /> : i + 1}
            </span>
            <span className={cn('text-[0.9375rem]', active ? 'font-bold text-white' : 'text-white/80')}>
              {text}
              <span className="sr-only">{` (${done ? status.done : active ? status.current : status.todo})`}</span>
            </span>
          </li>
        )
      })}
    </ol>
  )
}
