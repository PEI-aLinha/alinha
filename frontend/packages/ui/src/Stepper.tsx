import { Check } from 'lucide-react'
import { cn } from './cn'

export interface Step {
  label: string
}

interface StepperProps {
  steps: Step[]
  /** Index of the current step (0-based). Earlier steps are done, later ones are still to do. */
  current: number
  /** Names the list for screen readers, e.g. "Passos da avaliação". */
  label: string
  /** With it, done steps are buttons that go back to that step. */
  onStepClick?: (index: number) => void
  className?: string
}

/**
 * Progress through a multi-step flow (e.g. onboarding, an assessment). An ordered list on one line: the current step
 * is filled and has aria-current="step", done steps are ticked, and each step says in words whether it is done, so
 * colour is never the only cue. Labels truncate and the connectors stretch, so the steps never wrap. Narrow screens
 * show only the current step's label, with the room to read it; the others stay available to screen readers.
 */
export function Stepper({ steps, current, label, onStepClick, className }: StepperProps) {
  return (
    <nav aria-label={label} className={className}>
      <ol className="flex items-center gap-2">
        {steps.map((step, i) => {
          const state = i < current ? 'done' : i === current ? 'current' : 'todo'
          const status = state === 'done' ? 'concluído' : state === 'current' ? 'passo atual' : 'por fazer'
          const body = (
            <>
              <span
                aria-hidden
                className={cn(
                  'grid size-7 shrink-0 place-items-center rounded-full text-[0.8125rem] font-bold',
                  state === 'done' && 'bg-signal-soft text-brand',
                  state === 'current' && 'bg-brand text-white',
                  state === 'todo' && 'border border-line bg-paper text-muted',
                )}
              >
                {state === 'done' ? <Check className="size-3.5" strokeWidth={3} /> : i + 1}
              </span>
              <span
                className={cn(
                  'truncate text-[0.8125rem]',
                  state === 'current' ? 'font-bold text-ink' : 'font-semibold text-ink-soft max-sm:sr-only',
                )}
              >
                {step.label}
                <span className="sr-only">{` (${status})`}</span>
              </span>
            </>
          )
          return (
            <li
              key={i}
              title={step.label}
              aria-current={state === 'current' ? 'step' : undefined}
              className={cn(
                'flex min-w-0 flex-1 items-center gap-2 last:flex-none',
                state === 'current' ? 'max-sm:flex-auto' : 'max-sm:min-w-fit',
              )}
            >
              {state === 'done' && onStepClick ? (
                <button type="button" onClick={() => onStepClick(i)} className="flex min-w-0 items-center gap-2 rounded-full pr-1 hover:underline">
                  {body}
                </button>
              ) : (
                <span className="flex min-w-0 items-center gap-2">{body}</span>
              )}
              {i < steps.length - 1 && <span aria-hidden className={cn('h-px min-w-4 flex-1', i < current ? 'bg-brand' : 'bg-line-soft')} />}
            </li>
          )
        })}
      </ol>
    </nav>
  )
}
