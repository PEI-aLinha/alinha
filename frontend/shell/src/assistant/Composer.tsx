import { forwardRef, useState } from 'react'
import * as Popover from '@radix-ui/react-popover'
import { ArrowUp, Plus } from 'lucide-react'
import { cn } from '@alinha/ui'
import { MAX_MESSAGE_LENGTH } from './api'
import type { Suggestion } from './suggestions'

/** A suggestion to click, with its icon: in the empty conversation's grid and in the «+» menu. */
export function SuggestionButton({ suggestion, disabled, onPick, className }: {
  suggestion: Suggestion
  disabled: boolean
  onPick: (s: Suggestion) => void
  className?: string
}) {
  const Icon = suggestion.icon
  return (
    <button type="button" disabled={disabled} onClick={() => onPick(suggestion)}
      className={cn('lift flex items-center gap-3 text-left font-bold text-ink hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal disabled:opacity-50', className)}>
      <Icon className="size-[19px] flex-none text-brand" aria-hidden />
      <span>{suggestion.label}</span>
    </button>
  )
}

/** «+»: the suggestion shortcuts, also once the conversation has started. */
function Shortcuts({ suggestions, disabledFor, onPick }: {
  suggestions: readonly Suggestion[]
  disabledFor: (s: Suggestion) => boolean
  onPick: (s: Suggestion) => void
}) {
  const [open, setOpen] = useState(false)
  return (
    <Popover.Root open={open} onOpenChange={setOpen}>
      <Popover.Trigger type="button" aria-label="Sugestões" title="Sugestões"
        className="grid size-[38px] flex-none place-items-center rounded-full text-ink-soft hover:bg-paper-soft hover:text-ink focus-visible:outline-2 focus-visible:outline-signal">
        <Plus className="size-5" aria-hidden />
      </Popover.Trigger>
      <Popover.Portal>
        <Popover.Content side="top" align="start" sideOffset={10} collisionPadding={12} aria-label="Sugestões"
          className="z-[96] flex w-[330px] max-w-[calc(100vw-24px)] flex-col rounded-[14px] border border-line-soft bg-paper p-2 shadow-[0_18px_48px_rgb(var(--shadow-rgb)/0.16)] animate-pop-in">
          {suggestions.map((s) => (
            <SuggestionButton key={s.label} suggestion={s} disabled={disabledFor(s)}
              onPick={(picked) => { setOpen(false); onPick(picked) }}
              className="min-h-11 rounded-[9px] px-2.5 py-2 text-[0.8125rem]" />
          ))}
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  )
}

interface ComposerProps {
  draft: string
  onDraftChange: (text: string) => void
  onSubmit: () => void
  busy: boolean
  placeholder: string
  describedBy: string
  suggestions: readonly Suggestion[]
  disabledFor: (s: Suggestion) => boolean
  onPick: (s: Suggestion) => void
  /** The person is writing (each change): the caller throttles it. */
  onTyping?: () => void
}

/** One rounded bar: «+», the question (grows with the text, Enter sends) and the send button. */
export const Composer = forwardRef<HTMLTextAreaElement, ComposerProps>(function Composer(
  { draft, onDraftChange, onSubmit, busy, placeholder, describedBy, suggestions, disabledFor, onPick, onTyping }, ref,
) {
  return (
    <form noValidate aria-label="Escrever ao assistente" onSubmit={(e) => { e.preventDefault(); onSubmit() }}
      data-busy={busy} className="composer-glow flex items-end gap-2 rounded-[16px] border border-line-soft bg-paper p-2.5 shadow-[0_6px_24px_rgb(var(--shadow-rgb)/0.07)] focus-within:border-brand">
      <Shortcuts suggestions={suggestions} disabledFor={disabledFor} onPick={onPick} />
      <textarea
        ref={ref}
        rows={1}
        value={draft}
        onChange={(e) => { onDraftChange(e.target.value); if (e.target.value) onTyping?.() }}
        onKeyDown={(e) => {
          if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); onSubmit() }
        }}
        placeholder={placeholder}
        aria-label="A sua pergunta"
        aria-describedby={describedBy}
        maxLength={MAX_MESSAGE_LENGTH}
        className="max-h-32 min-w-0 flex-1 resize-none self-center bg-transparent py-1 text-[0.9375rem] leading-normal text-ink outline-none [field-sizing:content] placeholder:text-muted"
      />
      <button type="submit" disabled={!draft.trim() || busy} aria-label="Enviar mensagem" title="Enviar"
        className={cn('send-btn grid size-[38px] flex-none place-items-center rounded-full bg-brand text-white enabled:hover:bg-brand-deep focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand', busy && 'opacity-50')}>
        <ArrowUp className="size-[19px]" strokeWidth={2.2} aria-hidden />
      </button>
    </form>
  )
})
