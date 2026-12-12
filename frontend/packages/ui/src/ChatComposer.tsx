import { forwardRef, useId, type KeyboardEvent } from 'react'
import { ArrowUp } from 'lucide-react'
import { cn } from './cn'

interface ChatComposerProps {
  value: string
  onChange: (text: string) => void
  onSubmit: () => void
  /** Accessible name of the text box and of the form. */
  label: string
  maxLength: number
  placeholder?: string
  /** Help under the bar. Defaults to the keyboard shortcuts. */
  hint?: string
  /** A send is in flight: the button waits. */
  busy?: boolean
  /** The conversation cannot take messages (e.g. handed back): nothing can be typed or sent. */
  disabled?: boolean
  /** Called on each change that leaves text in the box; the caller throttles it. */
  onTyping?: () => void
  /** The counter shows from this share of `maxLength` (default 0.8). */
  counterFrom?: number
  className?: string
}

const DEFAULT_HINT = 'Enter envia. Shift+Enter muda de linha.'
const DEFAULT_COUNTER_FROM = 0.8

/**
 * The chat's input bar, like the assistant's: one rounded bar with a text box that grows with the text, Enter to
 * send, Shift+Enter for a new line, a round send button, and a character counter once the limit is near.
 */
export const ChatComposer = forwardRef<HTMLTextAreaElement, ChatComposerProps>(function ChatComposer(
  { value, onChange, onSubmit, label, maxLength, placeholder, hint = DEFAULT_HINT, busy = false, disabled = false, onTyping, counterFrom = DEFAULT_COUNTER_FROM, className },
  ref,
) {
  const hintId = useId()
  const canSend = !!value.trim() && !busy && !disabled
  const showCounter = value.length >= maxLength * counterFrom
  const send = () => { if (canSend) onSubmit() }
  const onKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.key !== 'Enter' || e.shiftKey || e.nativeEvent.isComposing) return
    e.preventDefault()
    send()
  }

  return (
    <form noValidate aria-label={label} onSubmit={(e) => { e.preventDefault(); send() }} className={cn('flex flex-col gap-1.5', className)}>
      <div className={cn('flex items-end gap-2 rounded-[16px] border border-line-soft bg-paper p-2.5 focus-within:border-brand', disabled && 'opacity-60')}>
        <textarea
          ref={ref}
          rows={1}
          value={value}
          disabled={disabled}
          maxLength={maxLength}
          placeholder={placeholder}
          aria-label={label}
          aria-describedby={hintId}
          onChange={(e) => { onChange(e.target.value); if (e.target.value) onTyping?.() }}
          onKeyDown={onKeyDown}
          className="max-h-32 min-w-0 flex-1 resize-none self-center bg-transparent py-1 text-[0.9375rem] leading-normal text-ink outline-none [field-sizing:content] placeholder:text-muted"
        />
        <button type="submit" disabled={!canSend} aria-label="Enviar mensagem" title="Enviar"
          className={cn('grid size-[38px] flex-none place-items-center rounded-full bg-brand text-white enabled:hover:bg-brand-deep focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-brand', !canSend && 'opacity-50')}>
          <ArrowUp className="size-[19px]" strokeWidth={2.2} aria-hidden />
        </button>
      </div>
      <div className="flex items-center justify-between gap-3 px-1 text-[0.75rem] text-muted">
        <p id={hintId}>{hint}</p>
        {showCounter && <span aria-label={`${value.length} de ${maxLength} carateres`}>{value.length}/{maxLength}</span>}
      </div>
    </form>
  )
})
