import { forwardRef, useEffect, useState, type InputHTMLAttributes } from 'react'
import { TextInput } from './Field'

type Props = Omit<InputHTMLAttributes<HTMLInputElement>, 'type' | 'value' | 'onChange' | 'inputMode' | 'placeholder'> & {
  /** `yyyy-mm-dd`, or empty. */
  value: string
  /** Called with `yyyy-mm-dd` once the text is a real date, and with an empty string when it is cleared. */
  onValueChange: (iso: string) => void
  invalid?: boolean
}

/** `2026-12-05` → `05/12/2026`; anything else → empty. */
export function isoToDisplay(iso: string): string {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso)
  return m ? `${m[3]}/${m[2]}/${m[1]}` : ''
}

/** `05/12/2026` → `2026-12-05`; null when it is not a real calendar day (no 31/02, no 29/02 in a common year). */
export function displayToIso(text: string): string | null {
  const m = /^(\d{2})\/(\d{2})\/(\d{4})$/.exec(text)
  if (!m) return null
  const [day, month, year] = [Number(m[1]), Number(m[2]), Number(m[3])]
  const date = new Date(Date.UTC(year, month - 1, day))
  const real = date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day
  return real ? `${m[3]}-${m[2]}-${m[1]}` : null
}

/** Digits typed so far, with the slashes put in (`0512` → `05/12`). */
function mask(text: string): string {
  const digits = text.replace(/\D/g, '').slice(0, 8)
  return [digits.slice(0, 2), digits.slice(2, 4), digits.slice(4)].filter(Boolean).join('/')
}

/**
 * Date field in Portuguese format, dd/mm/aaaa, whatever the browser's language (a native `type="date"` follows the
 * browser's locale). The value is ISO (`yyyy-mm-dd`), so it goes straight into a query or a request.
 */
export const DateInput = forwardRef<HTMLInputElement, Props>(function DateInput({ value, onValueChange, invalid, onBlur, ...rest }, ref) {
  const [text, setText] = useState(() => isoToDisplay(value))
  // A value that changes from outside (a form reset, a filter cleared) replaces what was typed.
  useEffect(() => {
    setText((current) => (displayToIso(current) === value || (current === '' && value === '') ? current : isoToDisplay(value)))
  }, [value])

  const unreadable = text.length === 10 && displayToIso(text) === null
  return (
    <TextInput
      ref={ref}
      {...rest}
      type="text"
      inputMode="numeric"
      autoComplete="off"
      placeholder="dd/mm/aaaa"
      maxLength={10}
      value={text}
      invalid={invalid || unreadable}
      onChange={(e) => {
        const next = mask(e.target.value)
        setText(next)
        if (next === '') onValueChange('')
        else {
          const iso = displayToIso(next)
          if (iso) onValueChange(iso)
        }
      }}
      onBlur={(e) => {
        // A half-typed date is not kept: the field goes back to the last real date.
        if (text !== '' && displayToIso(text) === null) setText(isoToDisplay(value))
        onBlur?.(e)
      }}
    />
  )
})
