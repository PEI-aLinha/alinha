import { Check, Sparkles } from 'lucide-react'
import { cn } from '@alinha/ui'
import { AssistantMark } from './AssistantMark'
import { AVATAR_INDENT } from './layout'
import { stageLabel, type Stage } from './stream'
import type { TypingRole } from './typing'

/** The finished steps shown; the older ones collapse into «+N passos». */
export const MAX_VISIBLE_DONE = 3
export const NEUTRAL_STEP = 'A pensar…'
const NEUTRAL_LABEL = 'O assistente está a escrever'

const TYPING_TEXT: Readonly<Record<TypingRole, string>> = {
  ai: 'O assistente está a escrever',
  consultant: 'A equipa está a escrever',
  client: 'O cliente está a escrever',
}

/** Someone else is writing: three bouncing dots and who they are. The text is for everyone, the dots are decorative. */
export function Typing({ who = 'ai', text: label }: { who?: TypingRole; text?: string }) {
  const text = TYPING_TEXT[who]
  const visible = label ?? text
  return (
    <div className="flex items-end gap-3">
      {who === 'ai' ? <AssistantMark /> : <AssistantMark>{who === 'client' ? 'C' : 'E'}</AssistantMark>}
      <div role="status" aria-label={text} className="flex items-center gap-2.5 rounded-[16px_16px_16px_4px] bg-paper-soft px-4 py-3">
        <span aria-hidden className="flex gap-1.5">
          {[0, 150, 300].map((d) => (
            <span key={d} style={{ animationDelay: `${d}ms` }} className="typing-dot size-[7px] animate-bounce rounded-full motion-reduce:animate-none" />
          ))}
        </span>
        <span aria-hidden className="shimmer-text text-[0.9375rem] font-semibold">{visible.replace(/…$/, '')}…</span>
      </div>
    </div>
  )
}

/**
 * What the assistant is doing while it works (ADR 0027): the tools it has finished, ticked, then the step in progress
 * with the highlight sweeping over its text. The texts are the core's, never the model's. Only the active line is a
 * live region, so a screen reader hears each new step once, and the animation (CSS only, off with reduced motion) says
 * nothing.
 */
export function Progress({ stage = null, done = [] }: { stage?: Stage | null; done?: readonly string[] }) {
  const hidden = Math.max(0, done.length - MAX_VISIBLE_DONE)
  const shown = done.slice(hidden)
  const current = stage === null ? NEUTRAL_STEP : stageLabel(stage)
  return (
    <div className={cn('flex flex-col gap-2', AVATAR_INDENT)}>
      {done.length > 0 && (
        <ul aria-label="Passos concluídos" className="flex flex-col gap-1">
          {hidden > 0 && <li className="text-[0.75rem] text-muted">+{hidden} {hidden === 1 ? 'passo' : 'passos'}</li>}
          {shown.map((label, i) => (
            <li key={`${hidden + i}-${label}`} className="flex items-center gap-2 text-[0.8125rem] text-ink-soft">
              <Check className="tick-pop size-3.5 flex-none text-brand" strokeWidth={2.5} aria-hidden />
              <span>{label}</span>
            </li>
          ))}
        </ul>
      )}
      <p role="status" aria-live="polite" aria-label={stage === null ? NEUTRAL_LABEL : undefined} className="flex min-h-11 items-center gap-3 self-start py-1 pr-2">
        <span aria-hidden data-testid="ai-orb" className="ai-orb grid size-9 flex-none place-items-center">
          <Sparkles className="ai-sparkle size-[18px]" strokeWidth={2.2} />
        </span>
        <span key={current} className="shimmer-text step-in text-[1.0625rem] font-bold">{current}</span>
      </p>
    </div>
  )
}
