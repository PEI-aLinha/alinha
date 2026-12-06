import { useEffect, useRef, useState } from 'react'
import { CalendarDays } from 'lucide-react'
import { cn } from './cn'
import { controlClass } from './controlClass'

const DIGITS_IN_DATE = 8
const ISO_DATE = /^(\d{4})-(\d{2})-(\d{2})$/
const PT_DATE = /^(\d{2})\/(\d{2})\/(\d{4})$/

/** `yyyy-mm-dd` when the parts make a real calendar day, otherwise null. */
function isoOf(year: string, month: string, day: string): string | null {
  const date = new Date(Date.UTC(Number(year), Number(month) - 1, Number(day)))
  const real = date.getUTCFullYear() === Number(year) && date.getUTCMonth() === Number(month) - 1 && date.getUTCDate() === Number(day)
  return real ? `${year}-${month}-${day}` : null
}

/** `dd/mm/aaaa` (or an ISO date, as pasted from elsewhere) to `yyyy-mm-dd`; null when it is not a real day. */
export function parsePtDate(text: string): string | null {
  const trimmed = text.trim()
  const pt = PT_DATE.exec(trimmed)
  if (pt) return isoOf(pt[3], pt[2], pt[1])
  const iso = ISO_DATE.exec(trimmed)
  return iso ? isoOf(iso[1], iso[2], iso[3]) : null
}

/** `yyyy-mm-dd` to `dd/mm/aaaa`; anything else to an empty field. */
export function formatPtDate(iso: string): string {
  const match = ISO_DATE.exec(iso)
  return match ? `${match[3]}/${match[2]}/${match[1]}` : ''
}

/** The ISO date when it lies within `min`..`max` (both ISO, both optional), otherwise null. */
function withinRange(iso: string | null, min?: string, max?: string): string | null {
  if (iso === null) return null
  if (min && iso < min) return null
  if (max && iso > max) return null
  return iso
}

/** What someone types, as `dd/mm/aaaa` with the slashes put in for them (at most 8 digits). */
function maskTyped(text: string): string {
  if (ISO_DATE.test(text.trim())) return formatPtDate(text.trim())
  const digits = text.replace(/\D/g, '').slice(0, DIGITS_IN_DATE)
  return [digits.slice(0, 2), digits.slice(2, 4), digits.slice(4)].filter(Boolean).join('/')
}

export interface DateInputProps {
  id?: string
  /** The date as `yyyy-mm-dd`, or `''` for none. */
  value: string
  /** Called with `yyyy-mm-dd` once the field holds a real day, and with `''` when it is cleared or incomplete. */
  onChange: (value: string) => void
  invalid?: boolean
  describedBy?: string
  required?: boolean
  disabled?: boolean
  /** Accessible name when there is no `<label>` (e.g. inside `Field`, there is). */
  ariaLabel?: string
  /** Earliest day, as `yyyy-mm-dd`: limits the calendar, and a typed or pasted day before it is unreadable (like 31/02). */
  min?: string
  /** Latest day, as `yyyy-mm-dd`: limits the calendar, and a typed or pasted day after it is unreadable (like 31/02). */
  max?: string
  className?: string
}

/**
 * A date field in European Portuguese: always typed and shown as `dd/mm/aaaa`, whatever the browser's language (a
 * native `type="date"` shows `mm/dd/yyyy` in an English browser). The slashes are put in while typing. The calendar
 * button opens the browser's own calendar. The value going in and out is ISO (`yyyy-mm-dd`), as the API takes it.
 * A field left with something that is not a real day, or a day outside `min`..`max`, is marked invalid once it loses
 * focus.
 */
export function DateInput({ id, value, onChange, invalid, describedBy, required, disabled, ariaLabel, min, max, className }: DateInputProps) {
  const [text, setText] = useState(() => formatPtDate(value))
  const [touched, setTouched] = useState(false)
  const picker = useRef<HTMLInputElement>(null)
  const read = (typed: string) => withinRange(parsePtDate(typed), min, max)

  // A value set from outside (a reset, the URL) replaces what is typed, unless it is what the text already says.
  useEffect(() => {
    setText((current) => ((withinRange(parsePtDate(current), min, max) ?? '') === value ? current : formatPtDate(value)))
  }, [value, min, max])

  const type = (typed: string) => {
    const masked = maskTyped(typed)
    setText(masked)
    const iso = read(masked)
    if (iso) onChange(iso)
    else if (value !== '') onChange('')
  }
  // A parent may refuse what it was given (keep its old date instead of `''`): once left, show what the form holds.
  const leave = () => {
    setTouched(true)
    if ((read(text) ?? '') !== value) setText(formatPtDate(value))
  }
  const pick = (iso: string) => {
    setText(formatPtDate(iso))
    onChange(iso)
  }
  const openCalendar = () => {
    try {
      picker.current?.showPicker?.()
    } catch {
      // Some browsers only open it from certain gestures: the field still takes typing.
    }
  }
  const unreadable = touched && text !== '' && read(text) === null

  return (
    <div className={cn('relative', className)}>
      <input id={id} type="text" inputMode="numeric" autoComplete="off" placeholder="dd/mm/aaaa" maxLength={10}
        value={text} onChange={(e) => type(e.target.value)} onBlur={leave}
        aria-label={ariaLabel} aria-describedby={describedBy} aria-required={required || undefined}
        aria-invalid={invalid || unreadable || undefined} disabled={disabled}
        className={cn(controlClass(invalid || unreadable), 'pr-12 tabular-nums')} />
      <button type="button" onClick={openCalendar} disabled={disabled} aria-label="Abrir calendário"
        className="absolute right-2 top-1/2 grid size-9 -translate-y-1/2 place-items-center rounded-[8px] text-ink-soft hover:bg-paper-soft hover:text-ink disabled:pointer-events-none">
        <CalendarDays className="size-4" aria-hidden />
      </button>
      {/* The browser's calendar, kept out of sight and of the tab order: only the button opens it. */}
      <input ref={picker} type="date" tabIndex={-1} aria-hidden value={value} min={min} max={max}
        onChange={(e) => pick(e.target.value)} className="pointer-events-none absolute bottom-0 right-2 size-0 opacity-0" />
    </div>
  )
}
