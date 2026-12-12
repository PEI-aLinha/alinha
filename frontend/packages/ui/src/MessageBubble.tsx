import type { ReactNode } from 'react'
import { UserCheck } from 'lucide-react'
import { cn } from './cn'

export type BubbleVariant = 'user' | 'assistant' | 'consultant'

interface MessageBubbleProps {
  /** `user` sits on the right, `assistant` and `consultant` on the left with a round mark. */
  variant: BubbleVariant
  /** Who speaks («Cliente», «Equipa»), shown above the bubble. */
  label?: string
  /** Secondary line under the bubble, e.g. the time. */
  meta?: ReactNode
  children: ReactNode
  className?: string
}

const LABEL = 'text-[0.75rem] font-bold'
const BUBBLE = 'min-w-0 max-w-[540px] whitespace-pre-wrap break-words px-4 py-[11px] text-[0.9375rem] leading-normal'
const INDENT = 'pl-[42px]'

/** The round «a» (or the consultant's icon) next to a message. Decorative: the speaker is named in text. */
function Mark({ variant }: { variant: 'assistant' | 'consultant' }) {
  return (
    <span aria-hidden className="grid size-[30px] flex-none place-items-center rounded-full bg-brand text-[0.9375rem] font-extrabold leading-none text-white">
      {variant === 'consultant' ? <UserCheck className="size-4" /> : 'a'}
    </span>
  )
}

/**
 * One chat message with the look of the assistant chat: the person's on the right in a soft bubble, the assistant's
 * on the left with the «a» mark, the consultant's on the left with a brand outline. `children` is rendered as given
 * (plain text for untrusted messages; the line breaks are kept).
 */
export function MessageBubble({ variant, label, meta, children, className }: MessageBubbleProps) {
  if (variant === 'user') {
    return (
      <div className={cn('flex flex-col items-end gap-1', className)}>
        {label && <span className={cn('text-muted', LABEL)}>{label}</span>}
        <div className={cn(BUBBLE, 'rounded-[16px_16px_4px_16px] bg-paper-soft text-ink')}>{children}</div>
        {meta && <span className="text-[0.75rem] text-muted">{meta}</span>}
      </div>
    )
  }
  const isTeam = variant === 'consultant'
  return (
    <div className={cn('flex flex-col gap-1', className)}>
      {label && <span className={cn(INDENT, LABEL, isTeam ? 'text-brand' : 'text-muted')}>{label}</span>}
      <div className="flex items-end gap-3">
        <Mark variant={variant} />
        <div className={cn(BUBBLE, 'rounded-[16px_16px_16px_4px]', isTeam ? 'border border-brand bg-signal-soft/30' : 'border border-line-soft bg-paper')}>
          {children}
        </div>
      </div>
      {meta && <span className={cn(INDENT, 'text-[0.75rem] text-muted')}>{meta}</span>}
    </div>
  )
}
