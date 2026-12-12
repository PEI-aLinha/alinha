import { Check, Sparkles } from 'lucide-react'
import { AssistantMark } from './AssistantMark'
import { stageLabel, type Stage } from './stream'
import type { TypingRole } from './typing'

const TYPING_TEXT: Readonly<Record<TypingRole, string>> = {
  ai: 'O assistente está a escrever',
  consultant: 'A equipa está a escrever',
  client: 'O cliente está a escrever',
}

/** Someone else is writing: three bouncing dots and who they are. The text is for everyone, the dots are decorative. */
export function Typing({ who = 'ai' }: { who?: TypingRole }) {
  const text = TYPING_TEXT[who]
  return (
    <div className="flex items-end gap-3">
      {who === 'ai' ? <AssistantMark /> : <AssistantMark>{who === 'client' ? 'C' : 'E'}</AssistantMark>}
      <div role="status" aria-label={text} className="flex items-center gap-2.5 rounded-[16px_16px_16px_4px] bg-paper-soft px-4 py-3">
        <span aria-hidden className="flex gap-1.5">
          {[0, 150, 300].map((d) => (
            <span key={d} style={{ animationDelay: `${d}ms` }} className="size-[7px] animate-bounce rounded-full bg-muted motion-reduce:animate-none" />
          ))}
        </span>
        <span aria-hidden className="text-[0.8125rem] font-semibold text-ink-soft">{text}…</span>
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
export function Progress({ stage, done }: { stage: Stage; done: readonly string[] }) {
  return (
    <div className="flex flex-col gap-1.5 pl-[42px]">
      {done.length > 0 && (
        <ul aria-label="Passos concluídos" className="flex flex-col gap-1">
          {done.map((label, i) => (
            <li key={`${i}-${label}`} className="flex items-center gap-2 text-[0.8125rem] text-ink-soft">
              <Check className="size-3.5 flex-none text-brand" strokeWidth={2.5} aria-hidden />
              <span>{label}</span>
            </li>
          ))}
        </ul>
      )}
      <p aria-live="polite" className="flex items-center gap-2 text-[0.8125rem] font-semibold">
        <span aria-hidden className="grid size-[22px] flex-none place-items-center rounded-full bg-brand-soft text-brand">
          <Sparkles className="size-3.5" />
        </span>
        <span className="shimmer-text">{stageLabel(stage)}</span>
      </p>
    </div>
  )
}
