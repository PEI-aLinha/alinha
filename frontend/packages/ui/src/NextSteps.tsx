import { useId, useState, type ReactNode } from 'react'
import { Check, ChevronDown } from 'lucide-react'
import { cn } from './cn'

export interface NextStep {
  /** A short id, unique in the list. */
  id: string
  label: string
  /** What the step means, shown while it is not done. */
  hint?: string
  /** A short figure about the step ("7 ativos"), still shown once it is done. */
  meta?: string
  done: boolean
  /**
   * What to do now, shown only on the current step (the first not done): the page's own link or button, so this
   * package needs no router. Keep it secondary: the page's main action lives elsewhere.
   */
  action?: ReactNode
}

/** From this many finished steps on, they fold into one line so the open steps lead. */
const FOLD_DONE_FROM = 2

export interface NextStepsProps {
  title?: string
  /** One line of context under the title. */
  description?: ReactNode
  steps: readonly NextStep[]
}

/**
 * "What happens next" checklist, ported from the prototype: numbered steps, the current one tinted with its action,
 * the done ones struck through (folded into one line once there are two or more).
 */
export function NextSteps({ title = 'O que fazer a seguir', description, steps }: NextStepsProps) {
  const next = steps.findIndex((s) => !s.done)
  const done = steps.filter((s) => s.done).length
  const foldable = done >= FOLD_DONE_FROM && done < steps.length
  const [showDone, setShowDone] = useState(false)
  const hidden = foldable && !showDone
  const listId = useId()
  const titleId = useId()
  return (
    <section aria-labelledby={titleId} className="rounded-[16px] border border-line-soft bg-paper">
      <header className="flex items-start justify-between gap-4 border-b border-line-soft px-5 py-3.5">
        <div className="min-w-0">
          <h2 id={titleId} className="section-title">{title}</h2>
          {description && <p className="mt-0.5 text-[0.8125rem] text-ink-soft">{description}</p>}
        </div>
        <span className="shrink-0 text-[0.8125rem] font-semibold text-ink-soft">{done} de {steps.length} feitos</span>
      </header>
      {foldable && (
        <button type="button" aria-expanded={showDone} aria-controls={listId} onClick={() => setShowDone(!showDone)}
          className="flex w-full items-center gap-3.5 border-b border-line-soft px-5 py-3 text-left text-[0.8125rem] font-semibold text-ink-soft hover:bg-paper-soft">
          <span className="grid size-7 shrink-0 place-items-center rounded-full bg-signal-soft text-brand"><Check className="size-3.5" strokeWidth={3} aria-hidden /></span>
          <span className="flex-1">{done} {done === 1 ? 'passo concluído' : 'passos concluídos'}</span>
          <ChevronDown className={cn('size-4 transition-transform', showDone && 'rotate-180')} aria-hidden />
        </button>
      )}
      <ol id={listId}>
        {steps.map((step, i) => {
          if (hidden && step.done) return null
          const current = i === next
          return (
            <li key={step.id} aria-current={current ? 'step' : undefined}
              className={cn('flex items-center gap-3.5 border-b border-line-soft px-5 py-3.5 last:border-b-0', current && 'bg-signal-soft/40')}>
              <span className={cn('grid size-7 shrink-0 place-items-center rounded-full text-[0.75rem] font-extrabold',
                step.done ? 'bg-signal-soft text-brand' : current ? 'bg-brand text-white' : 'border border-line text-ink-soft')}>
                {step.done ? <Check className="size-3.5" strokeWidth={3} aria-label="Feito" /> : i + 1}
              </span>
              <div className="min-w-0 flex-1">
                <p className={cn('text-[0.9375rem]', step.done ? 'text-ink-soft line-through decoration-line' : 'font-bold')}>{step.label}</p>
                {step.hint && !step.done && <p className="text-[0.8125rem] text-ink-soft">{step.hint}</p>}
              </div>
              {step.meta && <span className="shrink-0 text-[0.8125rem] tabular-nums text-ink-soft max-md:hidden">{step.meta}</span>}
              {current && step.action && <span className="shrink-0">{step.action}</span>}
            </li>
          )
        })}
      </ol>
    </section>
  )
}
